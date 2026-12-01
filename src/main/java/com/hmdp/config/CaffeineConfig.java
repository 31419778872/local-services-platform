package com.hmdp.config;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.hmdp.entity.Shop;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.concurrent.TimeUnit;

/**
 * 商铺本地缓存（多级缓存 L1）
 * <p>
 * 只缓存热点商铺：命中时不再访问 Redis；TTL 仅作兜底，
 * 缓存一致性主要依赖更新店铺时主动删除 + Redis 广播失效。
 * </p>
 */
@Configuration
public class CaffeineConfig {

    @Bean
    public Cache<String, Shop> shopLocalCache() {
        return Caffeine.newBuilder()
                .initialCapacity(100)
                .maximumSize(1000)
                .expireAfterWrite(10, TimeUnit.MINUTES)
                .recordStats()
                .build();
    }
}
