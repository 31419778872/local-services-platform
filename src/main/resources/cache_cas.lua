-- 版本化写入：只有新版本不低于缓存中已有版本时才落库，防止旧值覆盖新值
-- KEYS[1] 缓存 key
-- ARGV[1] 新值 JSON（RedisData：data + expireTime + version）
-- ARGV[2] 新值版本（epoch millis，取商铺 updateTime）
-- ARGV[3] 物理 TTL（毫秒）
local cur = redis.call('get', KEYS[1])
if cur == false then
    redis.call('set', KEYS[1], ARGV[1], 'PX', ARGV[3])
    return 1
end
local ok, curObj = pcall(cjson.decode, cur)
-- 当前值为空串（防穿透标记）或旧格式（无 version）时允许写入
if not ok or curObj.version == nil or tonumber(ARGV[2]) >= tonumber(curObj.version) then
    redis.call('set', KEYS[1], ARGV[1], 'PX', ARGV[3])
    return 1
end
return 0
