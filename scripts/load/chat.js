// 场景三：流式问答（闭环模型）。VUS 个虚拟用户各自不停地提问，等一个回答完整结束（收到 done 事件）再问下一个，
// 对应"同时有 VUS 个人在用问答"。经过：网关鉴权 → 对话服务（限流、并发舱壁、额度预占）→ AI 服务（检索 + 离线回答，
// SSE 流式返回）→ 回答结束后结算额度、写消息、发引用事件。
// 每个账号同时最多 2 个回答（对话服务的单用户舱壁），31 个账号 → 并发上限 62。
import http from 'k6/http'
import { check } from 'k6'
import { Counter, Trend } from 'k6/metrics'
import { BASE, authHeaders, loginAll } from './common.js'

const rejected = new Counter('rejected_429')
const unavailable = new Counter('unavailable_503')
const serverErrors = new Counter('server_errors_5xx')
const incomplete = new Counter('stream_incomplete')
// 首字节时间：提问到收到第一个 SSE 事件（用户感受到"开始回答"的时间）
const firstByte = new Trend('chat_first_byte', true)

export const options = {
  scenarios: {
    chat: {
      executor: 'constant-vus',
      vus: Number(__ENV.VUS || 10),
      duration: __ENV.DURATION || '45s',
    },
  },
  summaryTrendStats: ['avg', 'p(50)', 'p(95)', 'p(99)', 'max'],
}

const QUESTIONS = [
  '年假有多少天？', '出差去上海住宿标准是多少？', '试用期工资打几折？', '周末加班怎么算加班费？',
  '代码合并要几个人 review？', '密码至少几位？', '餐补一天多少钱？', '服务器折旧几年？',
  '专业版承诺的可用性是多少？', '客户要 6 折谁来批？', '一般投诉几天内给处理方案？', '打卡范围有多大？',
]

export function setup() {
  const users = loginAll()
  // 每个账号找一个能看到的知识库（全公司共享的那个），提问时带上，让检索链路真正跑起来
  users.forEach((user) => {
    const res = http.get(`${BASE}/api/knowledge/bases?scope=all`, { ...authHeaders(user.token), tags: { name: 'kb_list' } })
    const bases = res.json('data') || []
    const shared = bases.find((kb) => kb.visibility === 'TENANT') || bases[0]
    user.kbId = shared ? String(shared.id) : undefined
  })
  return { users }
}

export default function (data) {
  // 第 N 个虚拟用户固定用第 N % 31 个账号：每个账号最多同时 2 个回答，正好落在单用户舱壁之内
  const user = data.users[(__VU - 1) % data.users.length]
  const question = QUESTIONS[Math.floor(Math.random() * QUESTIONS.length)]
  const res = http.post(`${BASE}/api/chat/stream`, JSON.stringify({ question, kbId: user.kbId }), {
    ...authHeaders(user.token, { 'Content-Type': 'application/json', Accept: 'text/event-stream' }),
    tags: { name: 'chat_stream' },
    timeout: '120s',
  })
  if (res.status === 429) rejected.add(1)
  else if (res.status === 503) unavailable.add(1)
  else if (res.status >= 500) serverErrors.add(1)
  const done = res.status === 200 && /event:\s*done/.test(res.body || '')
  if (res.status === 200 && !done) incomplete.add(1)
  if (res.status === 200) firstByte.add(res.timings.waiting)
  check(res, { 'stream done': () => done })
}

export { handleSummary } from './summary.js'
