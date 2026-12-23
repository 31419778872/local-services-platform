package com.hmdp.utils;

import lombok.Data;

import java.time.LocalDateTime;

@Data
public class RedisData {
    private LocalDateTime expireTime;
    private Object data;
    /**
     * 数据版本（epoch millis，取商铺 updateTime）：
     * 写入时由 Lua 脚本比较，旧版本不允许覆盖新版本
     */
    private Long version;
}
