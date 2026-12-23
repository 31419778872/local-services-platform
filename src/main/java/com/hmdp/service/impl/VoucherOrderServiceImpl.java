package com.hmdp.service.impl;

import cn.hutool.core.bean.BeanUtil;
import com.hmdp.config.SeckillMetrics;
import com.hmdp.dto.Result;
import com.hmdp.entity.VoucherOrder;
import com.hmdp.mapper.VoucherOrderMapper;
import com.hmdp.service.ISeckillVoucherService;
import com.hmdp.service.IVoucherOrderService;
import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.hmdp.utils.RedisIdWorker;
import com.hmdp.utils.TraceContext;
import com.hmdp.utils.UserHolder;
import lombok.extern.slf4j.Slf4j;
import org.redisson.RedissonShutdownException;
import org.redisson.api.RBlockingQueue;
import org.redisson.api.RDelayedQueue;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.ClassPathResource;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.connection.stream.*;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronizationAdapter;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import javax.annotation.PostConstruct;
import javax.annotation.PreDestroy;
import javax.annotation.Resource;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.*;

import static com.hmdp.utils.RedisConstants.LOCK_ORDER_KEY;
import static com.hmdp.utils.RedisConstants.SECKILL_ORDER_KEY;
import static com.hmdp.utils.RedisConstants.SECKILL_STOCK_KEY;
import static com.hmdp.utils.RedisConstants.SECKILL_STREAM_CONSUMER_PREFIX;
import static com.hmdp.utils.RedisConstants.SECKILL_STREAM_DLQ_KEY;
import static com.hmdp.utils.RedisConstants.SECKILL_STREAM_GROUP;
import static com.hmdp.utils.RedisConstants.SECKILL_STREAM_KEY;
import static com.hmdp.utils.RedisConstants.SECKILL_STREAM_RETRY_KEY;
import static com.hmdp.utils.RedisConstants.SECKILL_STREAM_RETRY_TTL_HOURS;

@Service
@Slf4j
public class VoucherOrderServiceImpl extends ServiceImpl<VoucherOrderMapper, VoucherOrder> implements IVoucherOrderService {
    @Resource
    private ISeckillVoucherService seckillVoucherService;
    @Resource
    private RedisIdWorker redisIdWorker;
    @Resource
    private StringRedisTemplate stringRedisTemplate;
    @Resource
    private RedissonClient redissonClient;
    @Resource
    private com.hmdp.mapper.SeckillVoucherMapper seckillVoucherMapper;
    @Resource
    private IVoucherOrderService self;
    @Resource
    private SeckillMetrics seckillMetrics;
    private static final DefaultRedisScript<Long> seckill_script;

    /**
     * 超时关单补偿脚本：回补 seckill:stock 库存并移除 seckill:order 一人一单标记
     */
    private static final DefaultRedisScript<Long> RESTORE_SECKILL_SCRIPT;

    private volatile boolean stopFlag = false;

    /**
     * pending-list 中单条消息的最大重试次数，超过后转入死信流
     */
    @Value("${hmdp.seckill.consumer.max-retry:3}")
    private int maxRetry;

    /**
     * 消费空闲时兜底扫描 pending-list 的间隔（毫秒）
     */
    @Value("${hmdp.seckill.consumer.pending-scan-interval-ms:60000}")
    private long pendingScanIntervalMs;

    /**
     * Stream 消费者名：未显式配置时按实例端口生成 c1-{port}，
     * 避免双实例共用同一消费者名导致 PEL 与重试计数互相干扰
     */
    @Value("${hmdp.seckill.consumer.name:}")
    private String consumerNameConfig;

    @Value("${server.port:8083}")
    private int serverPort;

    private String consumerName;

    static {
        seckill_script = new DefaultRedisScript<>();
        seckill_script.setLocation(new ClassPathResource("seckill.lua"));
        seckill_script.setResultType(Long.class);

        RESTORE_SECKILL_SCRIPT = new DefaultRedisScript<>();
        RESTORE_SECKILL_SCRIPT.setLocation(new ClassPathResource("restore_seckill.lua"));
        RESTORE_SECKILL_SCRIPT.setResultType(Long.class);
    }

    private final ExecutorService seckill_order_executors = Executors.newSingleThreadExecutor();

    @PostConstruct
    public void init() {
        consumerName = (consumerNameConfig == null || consumerNameConfig.isEmpty())
                ? SECKILL_STREAM_CONSUMER_PREFIX + serverPort
                : consumerNameConfig;
        seckill_order_executors.submit(new VoucherOrderHandler());
    }

    @PreDestroy
    public void destroy() {
        log.info("开始优雅关闭订单处理线程...");
        stopFlag = true;
        seckill_order_executors.shutdown();
        try {
            if (!seckill_order_executors.awaitTermination(5, TimeUnit.SECONDS)) {
                log.warn("订单处理线程池关闭超时，强制关闭...");
                seckill_order_executors.shutdownNow();
            }
        } catch (InterruptedException e) {
            log.error("等待订单处理线程池关闭时被打断", e);
            seckill_order_executors.shutdownNow();
            Thread.currentThread().interrupt();
        }
        log.info("订单处理线程池已关闭。");
    }

    private class VoucherOrderHandler implements Runnable {
        String queueName = SECKILL_STREAM_KEY;
        private long lastPendingScanAt = System.currentTimeMillis();

        @Override
        public void run() {
            // 启动时先扫一遍 PEL：上次进程退出时“已投递未 ACK”的消息，
            // 不会因为之后一直没出现新异常而永远滞留
            handlePendingList();
            while (!stopFlag && !Thread.currentThread().isInterrupted()) {
                try {
                    List<MapRecord<String, Object, Object>> list = stringRedisTemplate.opsForStream().read(
                            Consumer.from(SECKILL_STREAM_GROUP, consumerName),
                            StreamReadOptions.empty().count(1).block(Duration.ofSeconds(2)),
                            StreamOffset.create(queueName, ReadOffset.lastConsumed())
                    );
                    if (list == null || list.isEmpty()) {
                        scanPendingListIfIdle();
                        continue;
                    }
                    MapRecord<String, Object, Object> record = list.get(0);
                    Map<Object, Object> value = record.getValue();
                    VoucherOrder voucherOrder = BeanUtil.fillBeanWithMap(value, new VoucherOrder(), true);
                    // 从消息中恢复下单请求的 traceId，让异步消费日志与用户请求串成一条链路
                    TraceContext.setTraceId(value.get(TraceContext.TRACE_ID) == null ? null
                            : value.get(TraceContext.TRACE_ID).toString());
                    // 消息里带了 userId，消费线程同样能打上 userId
                    TraceContext.setUserId(voucherOrder.getUserId());
                    try {
                        handleVoucherOrder(voucherOrder);
                        stringRedisTemplate.opsForStream().acknowledge(queueName, SECKILL_STREAM_GROUP, record.getId());
                    } finally {
                        TraceContext.clear();
                    }
                } catch (RedissonShutdownException | DataAccessException e) {
                    // NOGROUP 也是 DataAccessException：消费组未创建时不能当作 Redis 故障退出
                    if (isNoGroupError(e)) {
                        log.warn("消费组 {} 尚未创建，休眠后重试；可执行 XGROUP CREATE {} {} 0 MKSTREAM 初始化",
                                SECKILL_STREAM_GROUP, SECKILL_STREAM_KEY, SECKILL_STREAM_GROUP);
                        sleepQuietly(1000);
                        continue;
                    }
                    log.warn("Redis 连接异常或 Redisson 已关闭，主消费线程退出。", e);
                    break;
                } catch (Exception e) {
                    if (!stopFlag && !Thread.currentThread().isInterrupted()) {
                        log.error("处理订单异常", e);
                        lastPendingScanAt = System.currentTimeMillis();
                        handlePendingList();
                    } else {
                        log.warn("接收到关闭信号，不再处理订单异常。");
                    }
                }
            }
            log.info("主消费线程正常退出。");
        }

        /**
         * 空闲时按固定间隔兜底扫一遍 PEL：覆盖“消息处理成功但 ACK 丢失”等
         * 不会触发异常分支的滞留路径
         */
        private void scanPendingListIfIdle() {
            if (System.currentTimeMillis() - lastPendingScanAt < pendingScanIntervalMs) {
                return;
            }
            lastPendingScanAt = System.currentTimeMillis();
            handlePendingList();
        }

        /**
         * 处理 PEL（pending-list）：按 consumer 归属读取“已投递但未 ACK”的消息。
         * 同一条消息每失败一次累加重试次数，超过 maxRetry 转入死信流并 ACK，
         * 避免一条毒消息永久阻塞队列头
         */
        private void handlePendingList() {
            int handled = 0;
            while (!stopFlag && !Thread.currentThread().isInterrupted()) {
                MapRecord<String, Object, Object> record = null;
                long retry = 0;
                try {
                    List<MapRecord<String, Object, Object>> list = stringRedisTemplate.opsForStream().read(
                            Consumer.from(SECKILL_STREAM_GROUP, consumerName),
                            StreamReadOptions.empty().count(1),
                            StreamOffset.create(queueName, ReadOffset.from("0"))
                    );
                    if (list == null || list.isEmpty()) {
                        break;
                    }
                    record = list.get(0);
                    handled++;
                    String messageId = record.getId().getValue();
                    retry = incrRetryCount(messageId);
                    if (retry > maxRetry) {
                        // 超过重试上限：转死信 + ACK 原消息，这条不再占用 PEL
                        moveToDeadLetter(record, retry);
                        stringRedisTemplate.opsForStream().acknowledge(queueName, SECKILL_STREAM_GROUP, record.getId());
                        clearRetryCount(messageId);
                        continue;
                    }
                    Map<Object, Object> value = record.getValue();
                    VoucherOrder voucherOrder = BeanUtil.fillBeanWithMap(value, new VoucherOrder(), true);
                    // pending-list 重试同样恢复 traceId
                    TraceContext.setTraceId(value.get(TraceContext.TRACE_ID) == null ? null
                            : value.get(TraceContext.TRACE_ID).toString());
                    // pending-list 重试同样恢复 userId
                    TraceContext.setUserId(voucherOrder.getUserId());
                    try {
                        handleVoucherOrder(voucherOrder);
                        stringRedisTemplate.opsForStream().acknowledge(queueName, SECKILL_STREAM_GROUP, record.getId());
                        clearRetryCount(messageId);
                    } finally {
                        TraceContext.clear();
                    }
                } catch (RedissonShutdownException | DataAccessException e) {
                    if (isNoGroupError(e)) {
                        log.warn("消费组 {} 不存在，PEL 必然为空，跳过 pending-list 扫描", SECKILL_STREAM_GROUP);
                        break;
                    }
                    log.warn("Redis 连接异常或 Redisson 已关闭，pending-list 处理线程退出。", e);
                    break;
                } catch (Exception e) {
                    if (!stopFlag && !Thread.currentThread().isInterrupted()) {
                        log.error("处理 pending-list 异常，messageId={}，已重试 {} 次",
                                record == null ? "-" : record.getId().getValue(), retry, e);
                        sleepQuietly(20);
                    } else {
                        log.warn("接收到关闭信号，不再处理 pending-list。");
                        break;
                    }
                }
            }
            if (handled > 0) {
                log.info("pending-list 本轮处理 {} 条消息后退出", handled);
            }
        }
    }

    private void handleVoucherOrder(VoucherOrder voucherOrder) {
        Long userId = voucherOrder.getUserId();
        // 锁按 userId + voucherId 分桶：同一用户抢不同券不应互相干扰，
        // 同一用户同一券的重复消息才会被串行化，再由幂等查询拦下
        RLock lock = redissonClient.getLock(LOCK_ORDER_KEY + userId + ":" + voucherOrder.getVoucherId());
        boolean islock = lock.tryLock();
        if (!islock) {
            log.warn("同用户同券的订单正在处理中，本条消息按重复处理。用户ID: {}，券ID: {}，订单ID: {}",
                    userId, voucherOrder.getVoucherId(), voucherOrder.getId());
            return;
        }
        try {
            self.createVoucher(voucherOrder);
        } finally {
            lock.unlock();
        }
    }

    /**
     * 累加消息重试次数：只有进入 pending-list 重试才会计数
     */
    private long incrRetryCount(String messageId) {
        Long count = stringRedisTemplate.opsForHash().increment(SECKILL_STREAM_RETRY_KEY, messageId, 1L);
        // 整个 Hash 统一续期，异常退出残留的 field 会随 Hash 一起过期
        stringRedisTemplate.expire(SECKILL_STREAM_RETRY_KEY, SECKILL_STREAM_RETRY_TTL_HOURS, TimeUnit.HOURS);
        return count == null ? 1L : count;
    }

    private void clearRetryCount(String messageId) {
        stringRedisTemplate.opsForHash().delete(SECKILL_STREAM_RETRY_KEY, messageId);
    }

    /**
     * 转入死信流：保留原始消息体 + 重试次数 + 失败时间，便于排查后人工回放
     */
    private void moveToDeadLetter(MapRecord<String, Object, Object> record, long retry) {
        Map<String, String> body = new HashMap<>();
        record.getValue().forEach((k, v) -> body.put(String.valueOf(k), String.valueOf(v)));
        body.put("retryCount", String.valueOf(retry));
        body.put("failedAt", LocalDateTime.now().toString());
        body.put("sourceId", record.getId().getValue());
        StringRecord dlqRecord = StreamRecords.newRecord().in(SECKILL_STREAM_DLQ_KEY).ofStrings(body);
        stringRedisTemplate.opsForStream().add(dlqRecord);
        seckillMetrics.recordDeadLetter("moved");
        log.error("订单消息超过最大重试次数（{} 次），已转入死信流 {}，messageId={}，orderId={}，userId={}",
                retry, SECKILL_STREAM_DLQ_KEY, record.getId().getValue(), body.get("id"), body.get("userId"));
    }

    /**
     * 消费组尚未创建时 XREADGROUP 会报 NOGROUP，这种情况 PEL 必然为空
     */
    private boolean isNoGroupError(Throwable e) {
        Throwable cause = e;
        while (cause != null) {
            String msg = cause.getMessage();
            if (msg != null && msg.contains("NOGROUP")) {
                return true;
            }
            cause = cause.getCause();
        }
        return false;
    }

    private void sleepQuietly(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    @Override
    @Transactional
    public Result seckillVoucher(Long voucherId) {
        Long userId = UserHolder.getUser().getId();
        long orderId = redisIdWorker.nextId("order");
        // traceId 随 Lua 脚本写入 Stream 消息：扣减与投递在同一脚本内原子完成，
        // 异步消费线程从消息中恢复链路 ID
        String traceId = TraceContext.getTraceId();
        Long result = stringRedisTemplate.execute(
                seckill_script,
                Collections.emptyList(),
                voucherId.toString(),
                userId.toString(),
                String.valueOf(orderId),
                traceId == null ? "" : traceId
        );
        int r = result.intValue();
        if (r != 0) {
            seckillMetrics.recordResult(r == 1 ? "out_of_stock" : "duplicate");
            return Result.fail(r == 1 ? "库存不足" : "不能重复下单");
        }
        seckillMetrics.recordResult("created");

        // 超时关单条目仍由应用侧投递（Redisson 内部协议不便放进 Lua），与消息投递非原子；
        // 条目丢失属于"漏关单"缺口，需由超时订单扫描任务兜底
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronizationAdapter() {
            @Override
            public void afterCommit() {
                RBlockingQueue<Long> blockingQueue = redissonClient.getBlockingQueue("order:timeout");
                RDelayedQueue<Long> delayedQueue = redissonClient.getDelayedQueue(blockingQueue);
                delayedQueue.offer(orderId, 15, TimeUnit.SECONDS);
            }
        });

        return Result.ok(orderId);
    }

    @Transactional
    @Override
    public void createVoucher(VoucherOrder voucherOrder) {
        Long userId = voucherOrder.getUserId();
        // 只统计有效订单（1 未支付、2 已支付）：已关单/已取消/已退款的订单不阻止用户重新抢购
        Integer count = query()
                .eq("user_id", userId)
                .eq("voucher_id", voucherOrder.getVoucherId())
                .in("status", 1, 2)
                .count();
        if (count > 0) {
            return;
        }
        boolean success = seckillVoucherService.update().
                setSql("stock=stock-1").
                eq("voucher_id", voucherOrder.getVoucherId()).gt("stock", 0)
                .update();
        if (!success) {
            return;
        }
        save(voucherOrder);
        log.info("异步订单落库成功，orderId={}，voucherId={}，userId={}",
                voucherOrder.getId(), voucherOrder.getVoucherId(), userId);
    }

    @Override
    @Transactional
    public void closeOrderAndRestoreStock(Long orderId) {
        boolean success = update()
                .set("status", 3)
                .eq("id", orderId)
                .eq("status", 1)
                .update();
        if (!success) {
            return;
        }
        VoucherOrder order = getById(orderId);
        if (order == null) {
            return;
        }
        seckillVoucherMapper.restoreStock(order.getVoucherId());
        // Redis 侧补偿放到事务提交后：回补 seckill:stock 并移除 seckill:order 标记，
        // 避免 DB 回滚后 Redis 库存虚高；条件更新成功才会走到这里，天然幂等不会重复回补
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronizationAdapter() {
            @Override
            public void afterCommit() {
                try {
                    stringRedisTemplate.execute(RESTORE_SECKILL_SCRIPT,
                            Arrays.asList(SECKILL_STOCK_KEY + order.getVoucherId(),
                                    SECKILL_ORDER_KEY + order.getVoucherId()),
                            order.getUserId().toString());
                    log.info("超时关单已回补 Redis 库存并移除下单标记，orderId = {}，voucherId = {}，userId = {}",
                            orderId, order.getVoucherId(), order.getUserId());
                } catch (Exception e) {
                    // 回补失败不影响关单结果，留给定时对账兜底
                    log.error("超时关单回补 Redis 库存/下单标记失败，orderId = {}", orderId, e);
                }
            }
        });
    }
}