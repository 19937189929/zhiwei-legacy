// 场景一：普通读接口（开放模型）。每秒发起 RATE 个请求，与系统处理快慢无关——系统跟不上时请求排队、
// 延迟上升或报错，这样才能看到真实的拐点（闭环模型会因为响应变慢而自动减压，掩盖问题）。
// 每个请求随机轮到 5 个常用页面接口中的一个，用不同账号的令牌，覆盖网关鉴权、三个业务服务、MySQL 与 Redis 缓存。
import http from 'k6/http'
import { check } from 'k6'
import { Counter } from 'k6/metrics'
import { BASE, authHeaders, loginAll } from './common.js'

const rejected = new Counter('rejected_429')
const unavailable = new Counter('unavailable_503')
const serverErrors = new Counter('server_errors_5xx')

export const options = {
  scenarios: {
    api: {
      executor: 'constant-arrival-rate',
      rate: Number(__ENV.RATE || 50),
      timeUnit: '1s',
      duration: __ENV.DURATION || '45s',
      preAllocatedVUs: Number(__ENV.VUS || 100),
      maxVUs: Number(__ENV.MAX_VUS || 600),
    },
  },
  summaryTrendStats: ['avg', 'p(50)', 'p(95)', 'p(99)', 'max'],
}

const READS = [
  ['users_me', '/api/users/me'],
  ['kb_list', '/api/knowledge/bases?scope=all'],
  ['conversations', '/api/conversations?page=1&size=20'],
  ['unread_count', '/api/notifications/unread-count'],
  ['quota', '/api/quota'],
]

export function setup() {
  return { users: loginAll() }
}

export default function (data) {
  const user = data.users[Math.floor(Math.random() * data.users.length)]
  const [name, path] = READS[Math.floor(Math.random() * READS.length)]
  const res = http.get(`${BASE}${path}`, { ...authHeaders(user.token), tags: { name } })
  if (res.status === 429) rejected.add(1)
  else if (res.status === 503) unavailable.add(1)
  else if (res.status >= 500) serverErrors.add(1)
  check(res, { 'status 200': (r) => r.status === 200 })
}

export { handleSummary } from './summary.js'
