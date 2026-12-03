package com.hmdp.service.impl;

import cn.hutool.core.bean.BeanUtil;
import cn.hutool.core.util.StrUtil;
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
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.*;

import static com.hmdp.utils.RedisConstants.SECKILL_ORDER_KEY;
import static com.hmdp.utils.RedisConstants.SECKILL_STOCK_KEY;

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
        String queueName = "stream.orders";

        @Override
        public void run() {
            while (!stopFlag && !Thread.currentThread().isInterrupted()) {
                try {
                    List<MapRecord<String, Object, Object>> list = stringRedisTemplate.opsForStream().read(
                            Consumer.from("g1", "c1"),
                            StreamReadOptions.empty().count(1).block(Duration.ofSeconds(2)),
                            StreamOffset.create(queueName, ReadOffset.lastConsumed())
                    );
                    if (list == null || list.isEmpty()) {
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
                        stringRedisTemplate.opsForStream().acknowledge(queueName, "g1", record.getId());
                    } finally {
                        TraceContext.clear();
                    }
                } catch (RedissonShutdownException | DataAccessException e) {
                    log.warn("Redis 连接异常或 Redisson 已关闭，主消费线程退出。", e);
                    break;
                } catch (Exception e) {
                    if (!stopFlag && !Thread.currentThread().isInterrupted()) {
                        log.error("处理订单异常", e);
                        handlePendingList();
                    } else {
                        log.warn("接收到关闭信号，不再处理订单异常。");
                    }
                }
            }
            log.info("主消费线程正常退出。");
        }

        private void handlePendingList() {
            while (!stopFlag && !Thread.currentThread().isInterrupted()) {
                try {
                    List<MapRecord<String, Object, Object>> list = stringRedisTemplate.opsForStream().read(
                            Consumer.from("g1", "c1"),
                            StreamReadOptions.empty().count(1),
                            StreamOffset.create(queueName, ReadOffset.from("0"))
                    );
                    if (list == null || list.isEmpty()) {
                        log.info("pending-list 处理完毕，退出。");
                        break;
                    }
                    MapRecord<String, Object, Object> record = list.get(0);
                    Map<Object, Object> value = record.getValue();
                    VoucherOrder voucherOrder = BeanUtil.fillBeanWithMap(value, new VoucherOrder(), true);
                    // pending-list 重试同样恢复 traceId
                    TraceContext.setTraceId(value.get(TraceContext.TRACE_ID) == null ? null
                            : value.get(TraceContext.TRACE_ID).toString());
                    // pending-list 重试同样恢复 userId
                    TraceContext.setUserId(voucherOrder.getUserId());
                    try {
                        handleVoucherOrder(voucherOrder);
                        stringRedisTemplate.opsForStream().acknowledge(queueName, "g1", record.getId());
                    } finally {
                        TraceContext.clear();
                    }
                } catch (RedissonShutdownException | DataAccessException e) {
                    log.warn("Redis 连接异常或 Redisson 已关闭，pending-list 处理线程退出。", e);
                    break;
                } catch (Exception e) {
                    if (!stopFlag && !Thread.currentThread().isInterrupted()) {
                        log.error("处理pending-list异常", e);
                        try {
                            Thread.sleep(20);
                        } catch (InterruptedException ie) {
                            Thread.currentThread().interrupt();
                            break;
                        }
                    } else {
                        log.warn("接收到关闭信号，不再处理 pending-list。");
                        break;
                    }
                }
            }
            log.info("pending-list 处理线程正常退出。");
        }
    }

    private void handleVoucherOrder(VoucherOrder voucherOrder) {
        Long userId = voucherOrder.getUserId();
        RLock lock = redissonClient.getLock("lock:order:" + userId);
        boolean islock = lock.tryLock();
        if (!islock) {
            log.error("不允许重复下单，用户ID: {}", userId);
            return;
        }
        try {
            self.createVoucher(voucherOrder);
        } finally {
            lock.unlock();
        }
    }

    @Override
    @Transactional
    public Result seckillVoucher(Long voucherId) {
        Long userId = UserHolder.getUser().getId();
        long orderId = redisIdWorker.nextId("order");
        Long result = stringRedisTemplate.execute(
                seckill_script,
                Collections.emptyList(),
                voucherId.toString(),
                userId.toString(),
                String.valueOf(orderId)
        );
        int r = result.intValue();
        if (r != 0) {
            seckillMetrics.recordResult(r == 1 ? "out_of_stock" : "duplicate");
            return Result.fail(r == 1 ? "库存不足" : "不能重复下单");
        }
        seckillMetrics.recordResult("created");

        VoucherOrder voucherOrder = new VoucherOrder();
        voucherOrder.setId(orderId);
        voucherOrder.setUserId(userId);
        voucherOrder.setVoucherId(voucherId);

        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronizationAdapter() {
            @Override
            public void afterCommit() {
                Map<String, String> map = new HashMap<>();
                map.put("id", voucherOrder.getId().toString());
                map.put("userId", voucherOrder.getUserId().toString());
                map.put("voucherId", voucherOrder.getVoucherId().toString());
                // 透传链路 ID，异步订单消费线程据此继续输出同一条链路日志
                String traceId = TraceContext.getTraceId();
                if (StrUtil.isNotBlank(traceId)) {
                    map.put(TraceContext.TRACE_ID, traceId);
                }
                stringRedisTemplate.opsForStream().add("stream.orders", map);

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
        Integer count = query().eq("user_id", userId).eq("voucher_id", voucherOrder.getVoucherId()).count();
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