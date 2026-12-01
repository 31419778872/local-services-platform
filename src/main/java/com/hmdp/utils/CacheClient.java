package com.hmdp.utils;

import cn.hutool.core.util.StrUtil;
import cn.hutool.json.JSONObject;
import cn.hutool.json.JSONUtil;
import com.hmdp.dto.Result;
import com.hmdp.entity.Shop;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.TimeoutUtils;
import org.springframework.stereotype.Component;

import java.sql.Time;
import java.time.LocalDateTime;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;

import static com.hmdp.utils.RedisConstants.CACHE_SHOP_KEY;
import static com.hmdp.utils.RedisConstants.LOCK_SHOP_KEY;

@Slf4j
@Component
public class CacheClient {
    private final StringRedisTemplate stringRedisTemplate;

    public CacheClient(StringRedisTemplate stringRedisTemplate) {
        this.stringRedisTemplate = stringRedisTemplate;
    }
    public void set(String key, Object value, Long time, TimeUnit unit) {

        stringRedisTemplate.opsForValue().set(key, JSONUtil.toJsonStr(value), time, unit);
    }
    public void setwithLogic(String key, Object value,Long time, TimeUnit unit) {
        RedisData redisData = new RedisData();
        redisData.setData(value);
        redisData.setExpireTime(LocalDateTime.now().plusSeconds(time));

        stringRedisTemplate.opsForValue().set(key, JSONUtil.toJsonStr(redisData), time, unit);
    }
    public <R,ID> R querywithpassthrough(String keyPrefix, ID id, Class<R> type, Function<  ID,R> dbFallback,Long time, TimeUnit unit) {
        String key=keyPrefix+id.toString();
        //1.CHAHUANCUN
        String json = stringRedisTemplate.opsForValue().get(key);
        //2.存在返回
        if(StrUtil.isNotBlank(json))
        {
            return JSONUtil.toBean(json,type);
        }
        if(json!=null)
        {
            return  null;
        }
        //3.不存在查数据库
        R r = dbFallback.apply(id);
        if(r==null)
        {
            stringRedisTemplate.opsForValue().set(key,"", time,unit);
            return null;
        }
        //4.不在数据库返回
        this.set(key, r, time, unit);

        //4.查完写回缓存
        return r;
    }
    private static  final ExecutorService executorService = Executors.newFixedThreadPool(10);
    public <R,ID> R querywithpassLogicalExpire(String keyPrefix ,ID id,Class<R> type, Function<  ID,R> dbFallback,Long time, TimeUnit unit) {
        String key = keyPrefix + id.toString();
        //1.CHAHUANCUN
        String json = stringRedisTemplate.opsForValue().get("cache_shop" + id);
        //2.存在返回
        if (StrUtil.isBlank(json)) {

            return null;
        }
        //命中需要取出缓存
        RedisData redisdata = JSONUtil.toBean(json, RedisData.class);
        R r = JSONUtil.toBean((JSONObject) redisdata.getData(), type);
        LocalDateTime expireTime = redisdata.getExpireTime();
        //查看缓存对比过期时间
        if (expireTime.isAfter(LocalDateTime.now()))
            return r;
        //过期获取锁使用旧数据开启独立线程实现缓存重建
        String lockKey = LOCK_SHOP_KEY + id;
        boolean islock = tryLock(lockKey);
        if (islock) {

            if (expireTime.isAfter(LocalDateTime.now())) {
                return r;
            }

            executorService.submit(() -> {
                try {
                    R r1 = dbFallback.apply(id);
                    this.setwithLogic(key, r1, time, unit);
                } catch (Exception e) {
                    throw new RuntimeException(e);
                } finally {
                    unLock(lockKey);
                }
            });
        }
            //获取锁失败使用旧数据
            return r;
    }
    private boolean tryLock(String key)
    {
        Boolean flag = stringRedisTemplate.opsForValue().setIfAbsent("cache_shop" + key, "1", 10, TimeUnit.SECONDS);
        return  flag;
    }
    private  void unLock(String key)
    {
        stringRedisTemplate.delete("cache_shop" + key);
    }



}
