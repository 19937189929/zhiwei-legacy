// 场景二：登录（开放模型）。登录要做 BCrypt 校验，是最吃 CPU 的接口，单独压。
// 每秒发起 RATE 次登录，账号轮流使用；压测期间登录限流已由 run_load.py 在 Nacos 里临时放宽。
import http from 'k6/http'
import { check } from 'k6'
import { Counter } from 'k6/metrics'
import { BASE, PASSWORD, TENANT, USERS } from './common.js'

const rejected = new Counter('rejected_429')
const unavailable = new Counter('unavailable_503')
const serverErrors = new Counter('server_errors_5xx')

export const options = {
  scenarios: {
    login: {
      executor: 'constant-arrival-rate',
      rate: Number(__ENV.RATE || 10),
      timeUnit: '1s',
      duration: __ENV.DURATION || '45s',
      preAllocatedVUs: Number(__ENV.VUS || 50),
      maxVUs: Number(__ENV.MAX_VUS || 400),
    },
  },
  summaryTrendStats: ['avg', 'p(50)', 'p(95)', 'p(99)', 'max'],
}

export default function () {
  const username = USERS[Math.floor(Math.random() * USERS.length)]
  const res = http.post(`${BASE}/api/auth/login`, JSON.stringify({ tenantCode: TENANT, username, password: PASSWORD }),
    { headers: { 'Content-Type': 'application/json' }, tags: { name: 'login' } })
  if (res.status === 429) rejected.add(1)
  else if (res.status === 503) unavailable.add(1)
  else if (res.status >= 500) serverErrors.add(1)
  check(res, { 'status 200': (r) => r.status === 200 })
}

export { handleSummary } from './summary.js'
