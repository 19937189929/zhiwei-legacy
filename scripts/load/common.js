// 压测公共部分：目标地址、演示账号、登录。
// 在 compose 网络里运行（见 run_load.py），默认经 Nginx（http://nginx）进入，走完整的 Nginx → 网关 → 服务链路。
import http from 'k6/http'

export const BASE = __ENV.BASE_URL || 'http://nginx'
export const TENANT = __ENV.TENANT || 'yunfan'
export const PASSWORD = __ENV.PASSWORD || 'Demo@123456'
// 演示企业里可正常登录的成员（排除额度用完、被锁定、已离职的账号）
export const USERS = (__ENV.USERS ||
  'zhou_my,lin_xf,song_wq,han_zq,xu_jn,chen_j,wang_lei,zhao_yu,sun_hao,qian_yi,he_jia,liu_yang,li_na,feng_tao,' +
  'guo_min,ma_xiao,tang_yue,xie_fang,luo_jun,zhu_ting,yang_fan,xu_qing,gao_peng,lu_xin,zheng_li,wu_qian,shen_yu,' +
  'jiang_hui,cao_wei,pan_yi,ye_lin').split(',')

const JSON_HEADERS = { 'Content-Type': 'application/json' }

export function login(username) {
  const res = http.post(`${BASE}/api/auth/login`, JSON.stringify({ tenantCode: TENANT, username, password: PASSWORD }),
    { headers: JSON_HEADERS, tags: { name: 'login' } })
  if (res.status !== 200) {
    throw new Error(`登录失败 ${username}: HTTP ${res.status} ${res.body}`)
  }
  return res.json('data.accessToken')
}

/** setup 阶段给每个账号登录一次，压测阶段复用令牌（只有登录场景才在压测阶段登录）。 */
export function loginAll() {
  return USERS.map((username) => ({ username, token: login(username) }))
}

export function authHeaders(token, extra = {}) {
  return { headers: { Authorization: `Bearer ${token}`, ...extra } }
}
