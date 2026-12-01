package com.hmdp.utils;

import lombok.Data;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import javax.annotation.Resource;
import java.awt.*;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.Date;

@Component
public class RedisIdWorker {
    @Resource
    private StringRedisTemplate stringRedisTemplate;
    public Long nextId(String keyPrefix){


        String key="icr:"+keyPrefix+":";

        //1.生成时间戳
        LocalDateTime now=LocalDateTime.now();
        LocalDateTime time=LocalDateTime.of(2022,1,1,0,0,0);
        long second = time.toEpochSecond(ZoneOffset.UTC);
        long second1 =now.toEpochSecond(ZoneOffset.UTC);
        second=second1-second;
        //2.生成序列号
        //2.1获取当前日期
        String date=now.format(DateTimeFormatter.ofPattern("yyyy:MM:dd"));
        long count = stringRedisTemplate.opsForValue().increment(key + date);

        return  second<<32|count;
    }


}