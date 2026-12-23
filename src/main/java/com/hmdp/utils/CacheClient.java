package com.hmdp.utils;

import cn.hutool.core.util.StrUtil;
import cn.hutool.json.JSONObject;
import cn.hutool.json.JSONUtil;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.util.Collections;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;

import static com.hmdp.utils.RedisConstants.CACHE_NULL_TTL;
import static com.hmdp.utils.RedisConstants.LOCK_SHOP_KEY;
import static com.hmdp.utils.RedisConstants.LOCK_SHOP_TTL;

@Slf4j
@Component
public class CacheClient {

    private final StringRedisTemplate stringRedisTemplate;

    /**
     * 缓存重建线程池：逻辑过期后由后台线程回源重建，不阻塞读请求
     */
    private static final ExecutorService CACHE_REBUILD_EXECUTOR = Executors.newFixedThreadPool(10);

    /**
     * 释放锁脚本：只有锁的持有者能删除，避免锁超时后误删别人的锁
     */
    private static final DefaultRedisScript<Long> UNLOCK_SCRIPT = new DefaultRedisScript<>(
            "if redis.call('get', KEYS[1]) == ARGV[1] then return redis.call('del', KEYS[1]) else return 0 end",
            Long.class);

    /**
     * 版本化写入脚本：比较缓存中已有值的 version，新版本不小于旧版本才写入，
     * 避免延迟到达的旧值（重建结果 / 后执行的更新）覆盖新值
     */
    private static final DefaultRedisScript<Long> CAS_SET_SCRIPT;

    static {
        CAS_SET_SCRIPT = new DefaultRedisScript<>();
        CAS_SET_SCRIPT.setLocation(new ClassPathResource("cache_cas.lua"));
        CAS_SET_SCRIPT.setResultType(Long.class);
    }

    public CacheClient(StringRedisTemplate stringRedisTemplate) {
        this.stringRedisTemplate = stringRedisTemplate;
    }

    public void set(String key, Object value, Long time, TimeUnit unit) {
        stringRedisTemplate.opsForValue().set(key, JSONUtil.toJsonStr(value), time, unit);
    }

    /**
     * 写入逻辑过期数据：
     * expireTime 是业务上的"逻辑过期时间"，Redis 物理 TTL 必须更长，
     * 这样过期后旧值仍在 Redis 中可读，才能做到"先返回旧值、再异步重建"。
     *
     * @return true = 已写入；false = 缓存中已有更新版本，本次写入被拒绝
     */
    public boolean setWithLogicalExpire(String key, Object value, long version,
                                        long logicalTtlMinutes, long physicalTtlMinutes) {
        return writeWithVersion(key, value, version, physicalTtlMinutes,
                LocalDateTime.now().plusMinutes(logicalTtlMinutes));
    }

    /**
     * 写入"逻辑已过期"的新值：expireTime 置为过去，读到即触发异步重建。
     * 用于更新店铺后引导读流量刷新 TTL，避免删缓存导致首读硬 miss。
     */
    public boolean setLogicalExpired(String key, Object value, long version, long physicalTtlMinutes) {
        return writeWithVersion(key, value, version, physicalTtlMinutes,
                LocalDateTime.now().minusSeconds(1));
    }

    /**
     * 版本化写入：Lua 内完成"读旧值 + 比较版本 + 条件写"，整个过程原子，旧版本直接返回 0
     */
    private boolean writeWithVersion(String key, Object value, long version,
                                     long physicalTtlMinutes, LocalDateTime expireTime) {
        RedisData redisData = new RedisData();
        redisData.setData(value);
        redisData.setExpireTime(expireTime);
        redisData.setVersion(version);
        Long result = stringRedisTemplate.execute(CAS_SET_SCRIPT,
                Collections.singletonList(key),
                JSONUtil.toJsonStr(redisData),
                String.valueOf(version),
                String.valueOf(TimeUnit.MINUTES.toMillis(physicalTtlMinutes)));
        return result != null && result == 1L;
    }

    /**
     * 方案一：空值防穿透（普通缓存 + 空串标记）
     * Redis 未命中 → 回源 DB → 不存在写空串、存在写 JSON
     */
    public <R, ID> R querywithpassthrough(String keyPrefix, ID id, Class<R> type, Function<ID, R> dbFallback,
                                          Long time, TimeUnit unit) {
        String key = keyPrefix + id;
        String json = stringRedisTemplate.opsForValue().get(key);
        if (StrUtil.isNotBlank(json)) {
            return JSONUtil.toBean(json, type);
        }
        if (json != null) {
            // 空串：之前查过且数据不存在，直接返回，避免穿透到 DB
            return null;
        }
        R r = dbFallback.apply(id);
        if (r == null) {
            stringRedisTemplate.opsForValue().set(key, "", time, unit);
            return null;
        }
        this.set(key, r, time, unit);
        return r;
    }

    /**
     * 方案二：逻辑过期 + 锁重建（防击穿）
     * 1. 未命中：回源 DB，写逻辑过期数据（不存在则写短 TTL 空串防穿透）
     * 2. 命中且未逻辑过期：直接返回
     * 3. 命中但已逻辑过期：先返回旧值，抢到锁的线程异步重建，其余请求拿旧值直接返回
     */
    public <R, ID> R queryWithLogicalExpire(String keyPrefix, ID id, Class<R> type, Function<ID, R> dbFallback,
                                            Function<R, Long> versionProvider,
                                            long logicalTtlMinutes, long physicalTtlMinutes) {
        String key = keyPrefix + id;
        String json = stringRedisTemplate.opsForValue().get(key);

        // 1. 缓存未命中：回源并写入逻辑过期数据
        if (json == null) {
            return loadAndCache(key, id, dbFallback, versionProvider, logicalTtlMinutes, physicalTtlMinutes);
        }
        // 2. 空串：数据不存在的防穿透标记
        if (StrUtil.isBlank(json)) {
            return null;
        }

        RedisData redisData = JSONUtil.toBean(json, RedisData.class);
        Object data = redisData.getData();
        R r = data == null ? null : JSONUtil.toBean((JSONObject) data, type);
        LocalDateTime expireTime = redisData.getExpireTime();

        // 3. 未逻辑过期：直接返回
        if (expireTime != null && expireTime.isAfter(LocalDateTime.now())) {
            return r;
        }

        // 4. 已逻辑过期：先返回旧值，再尝试抢锁异步重建
        String lockKey = LOCK_SHOP_KEY + id;
        String lockValue = UUID.randomUUID().toString();
        if (tryLock(lockKey, lockValue)) {
            try {
                CACHE_REBUILD_EXECUTOR.submit(() -> {
                    try {
                        refreshIfExpired(key, id, dbFallback, versionProvider, logicalTtlMinutes, physicalTtlMinutes);
                    } catch (Exception e) {
                        log.error("缓存重建失败，key = {}", key, e);
                    } finally {
                        unlock(lockKey, lockValue);
                    }
                });
            } catch (RejectedExecutionException e) {
                // 线程池已满/已关闭：立即释放锁，不必等 10 秒自然过期
                log.error("缓存重建任务提交失败，key = {}", key, e);
                unlock(lockKey, lockValue);
            }
        }
        // 无论是否抢到锁，都返回旧值，不阻塞读请求
        return r;
    }

    /**
     * 锁内重建：双重检查，确认仍处于逻辑过期状态才回源，避免重复重建
     */
    private <R, ID> void refreshIfExpired(String key, ID id, Function<ID, R> dbFallback,
                                          Function<R, Long> versionProvider,
                                          long logicalTtlMinutes, long physicalTtlMinutes) {
        String latest = stringRedisTemplate.opsForValue().get(key);
        if (latest != null) {
            if (StrUtil.isBlank(latest)) {
                // 期间已被标记为不存在，无需重建
                return;
            }
            RedisData latestData = JSONUtil.toBean(latest, RedisData.class);
            if (latestData.getExpireTime() != null
                    && latestData.getExpireTime().isAfter(LocalDateTime.now())) {
                // 已被其他线程重建完成
                return;
            }
        }
        log.info("缓存逻辑过期，异步重建，key = {}", key);
        loadAndCache(key, id, dbFallback, versionProvider, logicalTtlMinutes, physicalTtlMinutes);
    }

    /**
     * 回源 DB 并写缓存：有值写逻辑过期数据，无值写短 TTL 空串防穿透
     */
    private <R, ID> R loadAndCache(String key, ID id, Function<ID, R> dbFallback,
                                   Function<R, Long> versionProvider,
                                   long logicalTtlMinutes, long physicalTtlMinutes) {
        R r = dbFallback.apply(id);
        if (r == null) {
            // 空值防穿透：空值没有版本，不参与版本比较；
            // 数据被删除时也必须能覆盖缓存中的旧值，因此这里保持普通 SET
            stringRedisTemplate.opsForValue().set(key, "", CACHE_NULL_TTL, TimeUnit.MINUTES);
            return null;
        }
        long version = versionProvider == null ? 0L : versionProvider.apply(r);
        if (!setWithLogicalExpire(key, r, version, logicalTtlMinutes, physicalTtlMinutes)) {
            log.info("缓存中已有更新版本，本次回源结果未写入，key = {}，version = {}", key, version);
        }
        return r;
    }

    private boolean tryLock(String key, String value) {
        return Boolean.TRUE.equals(stringRedisTemplate.opsForValue()
                .setIfAbsent(key, value, LOCK_SHOP_TTL, TimeUnit.SECONDS));
    }

    private void unlock(String key, String value) {
        Long result = stringRedisTemplate.execute(UNLOCK_SCRIPT, Collections.singletonList(key), value);
        if (result == null || result == 0L) {
            // 锁已因租期到期被其他线程/实例抢走，本次释放是空操作（不会误删别人的锁）
            log.warn("释放锁未生效：锁已不属于当前持有者，key = {}", key);
        }
    }
}
