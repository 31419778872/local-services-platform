-- 超时关单后的 Redis 侧补偿：回补库存 + 移除一人一单标记
-- KEYS[1] = seckill:stock:{voucherId}  KEYS[2] = seckill:order:{voucherId}
-- ARGV[1] = userId
local stockKey = KEYS[1]
local orderKey = KEYS[2]
local userId = ARGV[1]

-- 活动结束/库存 key 已被清理时不再回补，避免重新造出脏库存 key
if redis.call('exists', stockKey) == 1 then
    redis.call('incrby', stockKey, 1)
end
redis.call('srem', orderKey, userId)
return 1
