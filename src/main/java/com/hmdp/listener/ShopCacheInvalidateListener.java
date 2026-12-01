package com.hmdp.listener;

import com.github.benmanes.caffeine.cache.Cache;
import com.hmdp.entity.Shop;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.connection.Message;
import org.springframework.data.redis.connection.MessageListener;
import org.springframework.stereotype.Component;

import javax.annotation.Resource;
import java.nio.charset.StandardCharsets;

/**
 * 监听缓存失效广播，删除其他实例的本地缓存，保证多实例下 L1 一致
 */
@Slf4j
@Component
public class ShopCacheInvalidateListener implements MessageListener {

    @Resource
    private Cache<String, Shop> shopLocalCache;

    @Override
    public void onMessage(Message message, byte[] pattern) {
        String key = new String(message.getBody(), StandardCharsets.UTF_8);
        shopLocalCache.invalidate(key);
        log.debug("收到缓存失效广播，删除本地缓存，key = {}", key);
    }
}
