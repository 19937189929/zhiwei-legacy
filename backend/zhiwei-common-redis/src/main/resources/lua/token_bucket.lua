-- 令牌桶限流（原子执行，集群内所有实例共享同一个桶）
-- KEYS[1]  桶的 key，HASH 结构：tokens 剩余令牌，ts 上次补充时间（毫秒）
-- ARGV[1]  桶容量（最大突发）
-- ARGV[2]  每秒补充的令牌数
-- ARGV[3]  本次需要的令牌数
-- ARGV[4]  key 的过期时间（秒），桶长时间不用自动消失
-- 返回 {是否放行 1/0, 还需等待的毫秒数}
--
-- 用 Redis 服务器的 TIME 而不是客户端传入的时间：多实例的机器时钟可能不一致，
-- 用客户端时间会让令牌补充忽快忽慢。Redis 5 起脚本按"效果复制"，允许调用 TIME。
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

-- 惰性补充：按距上次补充经过的时间计算应补的令牌，不需要定时任务
local elapsed = math.max(0, now - ts) / 1000.0
tokens = math.min(capacity, tokens + elapsed * rate)

local allowed = 0
local wait = 0
if tokens >= permits then
  tokens = tokens - permits
  allowed = 1
else
  wait = math.ceil((permits - tokens) / rate * 1000)
end

redis.call('HSET', KEYS[1], 'tokens', tostring(tokens), 'ts', tostring(now))
redis.call('EXPIRE', KEYS[1], ttl)
return {allowed, wait}
