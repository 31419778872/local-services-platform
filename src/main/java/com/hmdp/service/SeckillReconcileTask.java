package com.hmdp.service;

import com.hmdp.config.SeckillMetrics;
import com.hmdp.entity.SeckillVoucher;
import lombok.extern.slf4j.Slf4j;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.data.redis.core.Cursor;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.ScanOptions;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import javax.annotation.Resource;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;

import static com.hmdp.utils.RedisConstants.SECKILL_ORDER_KEY;
import static com.hmdp.utils.RedisConstants.SECKILL_RECONCILE_LOCK_KEY;
import static com.hmdp.utils.RedisConstants.SECKILL_STOCK_KEY;

/**
 * 秒杀库存 / 一人一单标记的定时对账兜底，以 DB 为唯一事实源。
 *
 * 超时关单补偿只能处理"订单已创建"的路径；以下情况会出现 Redis 预扣悬挂：
 * 1. Stream 消息彻底丢失（如 Lua 中 INCRBY/SADD 已执行但 XADD 失败，Redis Lua 无回滚）；
 * 2. 消费永久失败且始终未创建订单；
 * 3. createVoucher 静默降级（幂等跳过、DB 库存条件更新失败）后消息仍被 ACK。
 * 这些情况下延迟队列里只有 orderId，反查不到 voucherId/userId，无法自动回补。
 *
 * 校准规则：
 * - 标记：DB 有效订单（status in 1,2，与 createVoucher 幂等口径一致）在 Redis 缺标记 → 立即补；
 *   Redis 多出的标记需连续超过 grace 才移除（容忍下单消息在途）；
 * - 库存：与 DB 不一致且持续超过 grace 才用 CAS Lua 校准
 *   （正常"Redis 预扣已发生、订单尚未落库"的在途差会在毫秒级收敛，不能被误判成泄漏）。
 */
@Slf4j
@Service
@ConditionalOnProperty(prefix = "hmdp.seckill.reconcile", name = "enabled", havingValue = "true", matchIfMissing = true)
public class SeckillReconcileTask {

    @Resource
    private StringRedisTemplate stringRedisTemplate;

    @Resource
    private ISeckillVoucherService seckillVoucherService;

    @Resource
    private IVoucherOrderService voucherOrderService;

    @Resource
    private RedissonClient redissonClient;

    @Resource
    private SeckillMetrics seckillMetrics;

    /**
     * 同一差异持续超过该时长才执行修正，避免把在途状态误判为泄漏
     */
    @Value("${hmdp.seckill.reconcile.grace-ms:120000}")
    private long graceMs;

    /**
     * CAS 校准脚本：只有库存值仍等于观察到的值时才覆盖，避免覆盖并发抢占期间的扣减
     */
    private static final DefaultRedisScript<Long> CAS_STOCK_SCRIPT = new DefaultRedisScript<>(
            "if redis.call('get', KEYS[1]) == ARGV[1] then redis.call('set', KEYS[1], ARGV[2]) return 1 else return 0 end",
            Long.class);

    /**
     * voucherId -> 首次观察到的库存差异
     */
    private final Map<Long, StockMismatch> stockMismatches = new ConcurrentHashMap<>();

    /**
     * voucherId -> (userId -> 首次观察到"多余标记"的时间)，持续超过 grace 才 SREM
     */
    private final Map<Long, Map<String, Long>> staleMarkerCandidates = new ConcurrentHashMap<>();

    @Scheduled(fixedDelayString = "${hmdp.seckill.reconcile.interval-ms:60000}",
            initialDelayString = "${hmdp.seckill.reconcile.initial-delay-ms:30000}")
    public void reconcile() {
        // 多实例部署时只允许一个实例执行本轮对账
        RLock lock = redissonClient.getLock(SECKILL_RECONCILE_LOCK_KEY);
        if (!lock.tryLock()) {
            return;
        }
        try {
            Set<Long> voucherIds = scanSeckillVoucherIds();
            // 清理已不存在的活动对应的观察记录
            stockMismatches.keySet().retainAll(voucherIds);
            staleMarkerCandidates.keySet().retainAll(voucherIds);
            for (Long voucherId : voucherIds) {
                try {
                    reconcileVoucher(voucherId);
                } catch (Exception e) {
                    log.error("[对账] voucherId = {} 对账异常", voucherId, e);
                }
            }
        } finally {
            if (lock.isHeldByCurrentThread()) {
                lock.unlock();
            }
        }
    }

    /**
     * 对账范围以 Redis 中实际存在的库存 key 为准：只校准存量 key，不为已结束的活动重建脏 key
     */
    private Set<Long> scanSeckillVoucherIds() {
        Set<String> keys = new HashSet<>();
        stringRedisTemplate.execute((RedisCallback<Void>) connection -> {
            try (Cursor<byte[]> cursor = connection.scan(
                    ScanOptions.scanOptions().match(SECKILL_STOCK_KEY + "*").count(100).build())) {
                while (cursor.hasNext()) {
                    keys.add(new String(cursor.next(), StandardCharsets.UTF_8));
                }
            } catch (IOException e) {
                throw new IllegalStateException("SCAN 秒杀库存 key 失败", e);
            }
            return null;
        });
        Set<Long> voucherIds = new HashSet<>();
        for (String key : keys) {
            String suffix = key.substring(SECKILL_STOCK_KEY.length());
            try {
                voucherIds.add(Long.parseLong(suffix));
            } catch (NumberFormatException e) {
                log.warn("[对账] 忽略非法库存 key: {}", key);
            }
        }
        return voucherIds;
    }

    private void reconcileVoucher(Long voucherId) {
        String stockKey = SECKILL_STOCK_KEY + voucherId;
        String redisStockStr = stringRedisTemplate.opsForValue().get(stockKey);
        if (redisStockStr == null) {
            // 本轮扫描期间 key 被清理，跳过
            return;
        }
        SeckillVoucher seckillVoucher = seckillVoucherService.getById(voucherId);
        if (seckillVoucher == null || seckillVoucher.getStock() == null) {
            return;
        }
        long redisStock;
        try {
            redisStock = Long.parseLong(redisStockStr);
        } catch (NumberFormatException e) {
            log.error("[对账] voucherId = {} 的 Redis 库存值非法: {}", voucherId, redisStockStr);
            return;
        }
        int dbStock = seckillVoucher.getStock();
        long now = System.currentTimeMillis();

        // DB 为唯一事实源：有效订单 = status in (1,2)，与 createVoucher 的幂等口径一致
        Set<String> activeOrderUsers = voucherOrderService.query()
                .select("user_id")
                .eq("voucher_id", voucherId)
                .in("status", 1, 2)
                .list()
                .stream()
                .map(order -> order.getUserId().toString())
                .collect(Collectors.toSet());

        String orderKey = SECKILL_ORDER_KEY + voucherId;
        Set<String> rawMarkers = stringRedisTemplate.opsForSet().members(orderKey);
        Set<String> markers = rawMarkers == null ? Collections.emptySet() : rawMarkers;

        // 1. 补缺失的标记：DB 有有效订单但 Redis 没有 → 立即补，防止同一用户重复抢购
        List<String> missingMarkers = activeOrderUsers.stream()
                .filter(userId -> !markers.contains(userId))
                .collect(Collectors.toList());
        if (!missingMarkers.isEmpty()) {
            stringRedisTemplate.opsForSet().add(orderKey, missingMarkers.toArray(new String[0]));
            seckillMetrics.recordReconcile("marker_added");
            log.warn("[对账] voucherId = {} 补回缺失的下单标记，users = {}", voucherId, missingMarkers);
        }

        // 2. 移除多余的标记：Redis 有但 DB 无有效订单，连续超过 grace 才 SREM（容忍下单消息在途）
        Set<String> extraMarkers = new HashSet<>(markers);
        extraMarkers.removeAll(activeOrderUsers);
        Map<String, Long> candidates = staleMarkerCandidates.computeIfAbsent(voucherId, k -> new ConcurrentHashMap<>());
        candidates.keySet().retainAll(extraMarkers);
        for (String userId : extraMarkers) {
            candidates.putIfAbsent(userId, now);
        }
        List<String> toRemove = candidates.entrySet().stream()
                .filter(entry -> now - entry.getValue() >= graceMs)
                .map(Map.Entry::getKey)
                .collect(Collectors.toList());
        if (!toRemove.isEmpty()) {
            stringRedisTemplate.opsForSet().remove(orderKey, toRemove.toArray());
            toRemove.forEach(candidates::remove);
            seckillMetrics.recordReconcile("marker_removed");
            log.warn("[对账] voucherId = {} 移除无有效订单的下单标记，users = {}", voucherId, toRemove);
        }

        // 3. 库存校准：与 DB 不一致且持续超过 grace 才修正
        if (redisStock == dbStock) {
            stockMismatches.remove(voucherId);
            return;
        }
        StockMismatch mismatch = stockMismatches.get(voucherId);
        if (mismatch == null || mismatch.redisStock != redisStock || mismatch.dbStock != dbStock) {
            stockMismatches.put(voucherId, new StockMismatch(redisStock, dbStock, now));
            log.info("[对账] voucherId = {} 发现库存差异 redis = {}，db = {}，等待确认", voucherId, redisStock, dbStock);
            return;
        }
        if (now - mismatch.since < graceMs) {
            return;
        }
        // 差异持续存在：CAS 校准，若观察期间库存被并发修改则放弃，下一轮重新观察
        Long fixed = stringRedisTemplate.execute(CAS_STOCK_SCRIPT,
                Collections.singletonList(stockKey), redisStockStr, String.valueOf(dbStock));
        stockMismatches.remove(voucherId);
        if (fixed != null && fixed == 1L) {
            seckillMetrics.recordReconcile("stock_fixed");
            log.warn("[对账] voucherId = {} 库存已按 DB 校准：redis {} -> {}", voucherId, redisStock, dbStock);
        }
    }

    private static class StockMismatch {
        final long redisStock;
        final long dbStock;
        final long since;

        StockMismatch(long redisStock, long dbStock, long since) {
            this.redisStock = redisStock;
            this.dbStock = dbStock;
            this.since = since;
        }
    }
}
