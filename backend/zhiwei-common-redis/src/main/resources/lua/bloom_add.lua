-- 布隆过滤器写入。
-- KEYS[1] 位图 key；KEYS[2] 最近登记集合；ARGV[1] 原始值；ARGV[2..] k 个位偏移（Java 侧用双重哈希算好）
--
-- 1. 无论位图在不在，都先把原始值记进"最近登记"集合（1 小时过期）。重建过滤器时先读数据库、再 RENAME，
--    两步之间登记的 ID 会写到即将被覆盖的旧位图里而丢失；重建完成后重放这个集合就能补回来。
-- 2. 位图不存在（Redis 被清空、尚未构建）时不置位、返回 0：如果在这里新建位图，位图里只有这一个 ID，
--    查询会把其余所有已存在的 ID 判成"一定不存在"，造成大面积 404。返回 0 让调用方触发重建，
--    重建前查询按"位图缺失"放行。
redis.call('SADD', KEYS[2], ARGV[1])
redis.call('EXPIRE', KEYS[2], 3600)
if redis.call('EXISTS', KEYS[1]) == 0 then
  return 0
end
for i = 2, #ARGV do
  redis.call('SETBIT', KEYS[1], ARGV[i], 1)
end
return 1
