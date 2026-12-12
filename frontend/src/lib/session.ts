import type { AuthMe, UserProfile } from './types'

const TOKEN_KEY = 'zhiwei.token'
const USER_KEY = 'zhiwei.user'
const AUTHZ_KEY = 'zhiwei.authz'
const TENANT_KEY = 'zhiwei.tenantCode'

export const DEFAULT_TENANT_CODE = 'zhiwei'

export function readToken(): string | null {
  try {
    return localStorage.getItem(TOKEN_KEY)
  } catch {
    return null
  }
}

export function readUser(): UserProfile | null {
  try {
    const raw = localStorage.getItem(USER_KEY)
    return raw ? (JSON.parse(raw) as UserProfile) : null
  } catch {
    return null
  }
}

export function writeSession(token: string, user: UserProfile): void {
  try {
    localStorage.setItem(TOKEN_KEY, token)
    localStorage.setItem(USER_KEY, JSON.stringify(user))
  } catch {
    // 隐私模式下 localStorage 可能不可用，仅保留内存会话
  }
}

export function writeUser(user: UserProfile): void {
  try {
    localStorage.setItem(USER_KEY, JSON.stringify(user))
  } catch {
    // ignore
  }
}

/** 授权快照缓存：刷新页面时先用缓存渲染导航，后台再拉最新的。真正的校验永远在服务端。 */
export function readAuthz(): AuthMe | null {
  try {
    const raw = localStorage.getItem(AUTHZ_KEY)
    return raw ? (JSON.parse(raw) as AuthMe) : null
  } catch {
    return null
  }
}

export function writeAuthz(me: AuthMe | null): void {
  try {
    if (me) localStorage.setItem(AUTHZ_KEY, JSON.stringify(me))
    else localStorage.removeItem(AUTHZ_KEY)
  } catch {
    // ignore
  }
}

/** 上次登录使用的企业编码，登出后也保留，方便同一企业的成员下次登录。 */
export function readTenantCode(): string {
  try {
    return localStorage.getItem(TENANT_KEY) || DEFAULT_TENANT_CODE
  } catch {
    return DEFAULT_TENANT_CODE
  }
}

export function writeTenantCode(code: string): void {
  try {
    localStorage.setItem(TENANT_KEY, code)
  } catch {
    // ignore
  }
}

export function clearSession(): void {
  try {
    localStorage.removeItem(TOKEN_KEY)
    localStorage.removeItem(USER_KEY)
    localStorage.removeItem(AUTHZ_KEY)
  } catch {
    // ignore
  }
}
