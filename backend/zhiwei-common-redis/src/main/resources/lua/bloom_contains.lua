-- 布隆过滤器查询：k 个位全部为 1 才"可能存在"，任何一位为 0 就"一定不存在"。
-- 位图 key 不存在（Redis 被清空、过滤器尚未构建）时返回 1，按"可能存在"放行，
-- 绝不能因为过滤器缺失把所有合法请求都拦掉。
-- KEYS[1] 位图 key；ARGV 为 k 个位偏移
if redis.call('EXISTS', KEYS[1]) == 0 then
  return 1
end
for i = 1, #ARGV do
  if redis.call('GETBIT', KEYS[1], ARGV[i]) == 0 then
    return 0
  end
end
return 1
