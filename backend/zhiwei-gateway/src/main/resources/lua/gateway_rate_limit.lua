-- 网关限流：集群级令牌桶，返回 1 放行 / 0 拒绝。
-- 网关是 WebFlux，Redis 调用走 ReactiveStringRedisTemplate；脚本只返回一个整数，
-- 等待时间由 Java 按补充速率估算，避免 Lua 返回数组带来的反序列化差异。
-- KEYS[1] 桶 key（HASH：tokens 剩余，ts 上次补充毫秒）
-- ARGV[1] 容量 ARGV[2] 每秒补充 ARGV[3] 本次需要 ARGV[4] 过期秒数
local capacity = tonumber(ARGV[1])
local rate = tonumber(ARGV[2])
local permits = tonumber(ARGV[3])
local ttl = tonumber(ARGV[4])

local t = redis.call('TIME')
local now = tonumber(t[1]) * 1000 + math.floor(tonumber(t[2]) / 1000)

local bucket = redis.call('HMGET', KEYS[1], 'tokens', 'ts')
local tokens = tonumber(bucket[1])
local ts = tonumber(bucket[2])
if tokens == nil or ts == nil then
  tokens = capacity
  ts = now
end

tokens = math.min(capacity, tokens + math.max(0, now - ts) / 1000.0 * rate)
local allowed = 0
if tokens >= permits then
  tokens = tokens - permits
  allowed = 1
end
redis.call('HSET', KEYS[1], 'tokens', tostring(tokens), 'ts', tostring(now))
redis.call('EXPIRE', KEYS[1], ttl)
return allowed
