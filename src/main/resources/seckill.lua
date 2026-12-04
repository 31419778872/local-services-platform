local voucherId=ARGV[1]

local userId=ARGV[2]

local orderId=ARGV[3]

local traceId=ARGV[4]

local stockKey='seckill:stock:'..voucherId

local orderKey='seckill:order:'..voucherId

local stock=tonumber(redis.call('get',stockKey))
if(not stock or stock<=0)then
    return 1
end
if(redis.call('sismember',orderKey,userId)==1) then
    return 2
end
redis.call('incrby',stockKey,-1)
redis.call('sadd',orderKey,userId)
-- 扣减与投递在同一脚本内原子完成；traceId 随消息透传，异步消费线程据此续接同一条链路
if(traceId and traceId ~= '')then
    redis.call('xadd','stream.orders','*','id',orderId,'userId',userId,'voucherId',voucherId,'traceId',traceId)
else
    redis.call('xadd','stream.orders','*','id',orderId,'userId',userId,'voucherId',voucherId)
end
return 0