package com.hmdp.service.impl;

import cn.hutool.json.JSONUtil;
import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.github.benmanes.caffeine.cache.Cache;
import com.hmdp.config.RedisMessageConfig;
import com.hmdp.dto.Result;
import com.hmdp.entity.Shop;
import com.hmdp.mapper.ShopMapper;
import com.hmdp.service.IShopService;
import com.hmdp.utils.CacheClient;
import com.hmdp.utils.RedisData;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronizationAdapter;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import javax.annotation.Resource;
import java.time.LocalDateTime;
import java.util.concurrent.TimeUnit;

import static com.hmdp.utils.RedisConstants.CACHE_SHOP_KEY;
import static com.hmdp.utils.RedisConstants.CACHE_SHOP_LOGICAL_TTL;
import static com.hmdp.utils.RedisConstants.CACHE_SHOP_PHYSICAL_TTL;

/**
 * <p>
 * 服务实现类
 * </p>
 *
 * @author 虎哥
 * @since 2021-12-22
 */
@Slf4j
@Service
public class ShopServiceImpl extends ServiceImpl<ShopMapper, Shop> implements IShopService {

    @Resource
    private StringRedisTemplate stringRedisTemplate;

    @Resource
    private CacheClient cacheClient;

    @Resource
    private Cache<String, Shop> shopLocalCache;

    /**
     * 本地缓存开关：压测对照时可传 --hmdp.cache.local.enabled=false 关闭 L1
     */
    @Value("${hmdp.cache.local.enabled:true}")
    private boolean localCacheEnabled;

    @Override
    public Result queryById(Long id) {
        if (id == null) {
            return Result.fail("店铺id为空");
        }
        String key = CACHE_SHOP_KEY + id;

        // 1. Caffeine 本地缓存（L1），命中直接返回，不再访问 Redis
        Shop shop = localCacheEnabled ? shopLocalCache.getIfPresent(key) : null;
        if (shop != null) {
            log.debug("L1 本地缓存命中，key = {}", key);
            return Result.ok(shop);
        }

        // 2. Redis 缓存（L2）：逻辑过期 + 锁重建防击穿，空值短 TTL 防穿透
        shop = cacheClient.queryWithLogicalExpire(CACHE_SHOP_KEY, id, Shop.class, this::getById,
                CACHE_SHOP_LOGICAL_TTL, CACHE_SHOP_PHYSICAL_TTL);

        // 只回填真实数据：Caffeine 不允许存 null，空值由 Redis 空串兜底
        if (localCacheEnabled && shop != null) {
            shopLocalCache.put(key, shop);
            log.debug("回填 L1 本地缓存，key = {}", key);
        }
        return Result.ok(shop);
    }

    @Override
    @Transactional
    public Result update(Shop shop) {
        Long id = shop.getId();
        if (id == null) {
            return Result.fail("店铺id为空");
        }
        shop.setUpdateTime(LocalDateTime.now());
        // 1. 先更新数据库（不能写 update(shop)，否则会递归调用本方法）
        if (!updateById(shop)) {
            return Result.fail("店铺不存在");
        }
        // 2. 事务提交后再处理缓存：回滚时不能把缓存改成过期标记
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronizationAdapter() {
            @Override
            public void afterCommit() {
                expireShopCache(id);
            }
        });
        return Result.ok();
    }

    /**
     * 更新后的缓存处理：不删 L2，而是写入一个逻辑已过期的新值。
     * 后续读请求仍能立即命中并拿到新值，同时被引导进抢锁的异步重建路径刷新 TTL，
     * 避免删缓存后首读硬 miss 同步回源导致的阻塞。
     */
    private void expireShopCache(Long id) {
        String key = CACHE_SHOP_KEY + id;
        try {
            Shop latest = getById(id);
            if (latest != null) {
                RedisData redisData = new RedisData();
                redisData.setData(latest);
                // 逻辑过期时间置为过去：读到即触发异步重建
                redisData.setExpireTime(LocalDateTime.now().minusSeconds(1));
                stringRedisTemplate.opsForValue().set(key, JSONUtil.toJsonStr(redisData),
                        CACHE_SHOP_PHYSICAL_TTL, TimeUnit.MINUTES);
            } else {
                stringRedisTemplate.delete(key);
            }
        } catch (Exception e) {
            // 兜底：标记失败退回删除，避免旧值带着完整的逻辑 TTL 长期驻留
            log.error("商铺缓存写入逻辑过期标记失败，已降级删除，key = {}", key, e);
            stringRedisTemplate.delete(key);
        }
        // 清当前实例 L1 并广播其他实例清 L1，让读流量下沉到 L2 的过期标记
        shopLocalCache.invalidate(key);
        stringRedisTemplate.convertAndSend(RedisMessageConfig.SHOP_CACHE_INVALIDATE_CHANNEL, key);
        log.debug("更新后已写入逻辑过期的新值并广播清除 L1，key = {}", key);
    }



}



