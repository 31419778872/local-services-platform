package com.hmdp.service.impl;

import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.github.benmanes.caffeine.cache.Cache;
import com.hmdp.config.RedisMessageConfig;
import com.hmdp.dto.Result;
import com.hmdp.entity.Shop;
import com.hmdp.mapper.ShopMapper;
import com.hmdp.service.IShopService;
import com.hmdp.utils.CacheClient;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import javax.annotation.Resource;
import java.time.LocalDateTime;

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
        // 2. 再删缓存，保证一致性
        clearShopCache(id);
        return Result.ok();
    }

    /**
     * 删除商铺两级缓存：本地缓存 + Redis 缓存，并广播通知其他实例删除本地缓存
     */
    private void clearShopCache(Long id) {
        String key = CACHE_SHOP_KEY + id;
        // 删除当前实例的本地缓存
        shopLocalCache.invalidate(key);
        // 删除 Redis 缓存，下次查询回源 MySQL 重建
        stringRedisTemplate.delete(key);
        // 广播通知其他实例删除各自的本地缓存
        stringRedisTemplate.convertAndSend(RedisMessageConfig.SHOP_CACHE_INVALIDATE_CHANNEL, key);
        log.debug("已删除商铺缓存并广播失效，key = {}", key);
    }



}



