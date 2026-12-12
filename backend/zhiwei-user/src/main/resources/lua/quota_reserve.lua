-- 多级额度预占（原子执行）：一次提问要同时满足 个人 → 各级部门 → 企业总池 的余额，任一级不足都不放行。
-- 场景：对话开始前按预估 Token 预占，回答结束后结算。多个并发提问共享同一组 Redis 计数，
-- 不会各自读到"还有余额"而一起超支；部门、企业层面的并发（同部门很多人同时提问）同样被挡住。
--
-- KEYS[i]  第 i 级的预占 HASH{reservationId -> "tokens:expireAtMillis"}
--          个人 zw:quota:rsv:{userId}、部门 zw:quota:rsv:dept:{deptId}、企业 zw:quota:rsv:tenant:{tenantId}
-- ARGV[1]  reservationId 本次预占 ID（各级 HASH 里用同一个 field，释放时逐级 HDEL）
-- ARGV[2]  tokens        本次预占的 Token 数
-- ARGV[3]  nowMillis     当前毫秒时间戳（Java 传入）
-- ARGV[4]  reserveTtlMillis 单条预占的有效期，超时未结算视为放弃
-- ARGV[5]  hashTtlMillis    整个 HASH 的空闲过期时间
-- ARGV[5 + 2i - 1] 第 i 级本月已用（Java 从 MySQL 读出后传入）
-- ARGV[5 + 2i]     第 i 级本月上限
-- 返回 0 预占成功；返回 i（从 1 开始）表示第 i 级额度不足，Java 据此提示"个人 / 某部门 / 企业"额度用完。
--
-- 先检查所有级别、全部通过后才逐级写入：不会出现"个人记上了、部门失败了"的半成功状态，
-- 也就不需要回滚。已用与上限由 Java 传入，Lua 只做并发控制，MySQL 仍是最终账本。
local reservationId = ARGV[1]
local tokens = tonumber(ARGV[2])
local now = tonumber(ARGV[3])
local reserveTtl = tonumber(ARGV[4])
local hashTtl = tonumber(ARGV[5])

-- 汇总一级仍然有效的预占，顺手删掉过期条目：进程崩溃没来得及释放的预占不会永久占额度
local function activeReserved(key)
  local entries = redis.call('HGETALL', key)
  local reserved = 0
  for i = 1, #entries, 2 do
    local value = entries[i + 1]
    local sep = string.find(value, ':', 1, true)
    local amount = sep and tonumber(string.sub(value, 1, sep - 1)) or 0
    local expireAt = sep and tonumber(string.sub(value, sep + 1)) or 0
    if amount and expireAt and expireAt > now then
      reserved = reserved + amount
    else
      redis.call('HDEL', key, entries[i])
    end
  end
  return reserved
end

for i = 1, #KEYS do
  local used = tonumber(ARGV[5 + 2 * i - 1])
  local limit = tonumber(ARGV[5 + 2 * i])
  if used + activeReserved(KEYS[i]) + tokens > limit then
    return i
  end
end

local value = tostring(tokens) .. ':' .. tostring(now + reserveTtl)
for i = 1, #KEYS do
  redis.call('HSET', KEYS[i], reservationId, value)
  redis.call('PEXPIRE', KEYS[i], hashTtl)
end
return 0
