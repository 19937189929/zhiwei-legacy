-- 比较后删除：字段当前值仍等于读到的值时才删除。
-- 刷库期间同一文档又被引用、写入了更新的时间戳，就保留新值，留给下一轮刷库。
-- KEYS[1] HASH；ARGV 为 字段1, 值1, 字段2, 值2 ...
local deleted = 0
for i = 1, #ARGV, 2 do
  if redis.call('HGET', KEYS[1], ARGV[i]) == ARGV[i + 1] then
    redis.call('HDEL', KEYS[1], ARGV[i])
    deleted = deleted + 1
  end
end
return deleted
