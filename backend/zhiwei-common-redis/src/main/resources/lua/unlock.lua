-- 释放分布式锁：只有锁的值等于自己加锁时写入的随机令牌才删除。
-- GET 和 DEL 必须在一个脚本里原子执行：否则判断通过后锁恰好过期、又被别人拿到，
-- 接下来的 DEL 会误删别人的锁。
-- KEYS[1] 锁 key；ARGV[1] 加锁时写入的令牌
if redis.call('GET', KEYS[1]) == ARGV[1] then
  return redis.call('DEL', KEYS[1])
end
return 0
