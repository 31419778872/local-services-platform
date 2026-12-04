package com.hmdp.utils;

public class RedisConstants {
    public static final String LOGIN_CODE_KEY = "login:code:";
    public static final Long LOGIN_CODE_TTL = 2L;
    public static final String LOGIN_USER_KEY = "login:token:";
    public static final Long LOGIN_USER_TTL = 36000L;

    public static final Long CACHE_NULL_TTL = 2L;

    public static final Long CACHE_SHOP_TTL = 30L;
    /**
     * 逻辑过期时间（分钟）：到期后仍返回旧值，由抢到锁的线程异步重建
     */
    public static final Long CACHE_SHOP_LOGICAL_TTL = 30L;
    /**
     * 物理 TTL（分钟）：必须大于逻辑过期时间，否则物理过期一到旧值就消失，
     * 逻辑过期（返回旧值 + 异步重建）就失去意义
     */
    public static final Long CACHE_SHOP_PHYSICAL_TTL = 60L;
    public static final String CACHE_SHOP_KEY = "cache:shop:";

    public static final String LOCK_SHOP_KEY = "lock:shop:";
    public static final Long LOCK_SHOP_TTL = 10L;

    public static final String SECKILL_STOCK_KEY = "seckill:stock:";
    public static final String SECKILL_ORDER_KEY = "seckill:order:";
    public static final String SECKILL_RECONCILE_LOCK_KEY = "lock:seckill:reconcile";
    public static final String BLOG_LIKED_KEY = "blog:liked:";
    public static final String FEED_KEY = "feed:";
    public static final String SHOP_GEO_KEY = "shop:geo:";
    public static final String USER_SIGN_KEY = "sign:";
}
