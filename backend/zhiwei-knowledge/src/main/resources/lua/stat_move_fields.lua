-- 把若干计数字段从 KEYS[1] 原子地挪到 KEYS[2]（累加后删除源字段）。
-- 刷库任务用它把超出本轮批量上限的增量放回主 key，留给下一轮；原子执行保证不会出现"两边都有"或"两边都没有"。
-- ARGV 为字段名列表
local moved = 0
for i = 1, #ARGV do
  local v = redis.call('HGET', KEYS[1], ARGV[i])
  if v then
    redis.call('HINCRBY', KEYS[2], ARGV[i], v)
    redis.call('HDEL', KEYS[1], ARGV[i])
    moved = moved + 1
  end
end
return moved
