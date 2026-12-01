package com.hmdp.config;

import com.hmdp.listener.ShopCacheInvalidateListener;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.listener.ChannelTopic;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;

/**
 * Redis 发布订阅配置：多实例部署时广播本地缓存失效，保证各实例 L1 一致
 */
@Configuration
public class RedisMessageConfig {

    /** 商铺本地缓存失效广播频道 */
    public static final String SHOP_CACHE_INVALIDATE_CHANNEL = "cache:invalidate:shop";

    @Bean
    public RedisMessageListenerContainer shopCacheInvalidateContainer(RedisConnectionFactory connectionFactory,
                                                                     ShopCacheInvalidateListener listener) {
        RedisMessageListenerContainer container = new RedisMessageListenerContainer();
        container.setConnectionFactory(connectionFactory);
        container.addMessageListener(listener, new ChannelTopic(SHOP_CACHE_INVALIDATE_CHANNEL));
        return container;
    }
}
