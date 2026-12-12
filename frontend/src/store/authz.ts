import { create } from 'zustand'
import { useCallback } from 'react'
import { readAuthz, writeAuthz } from '@/lib/session'
import { menuPaths } from '@/lib/menus'
import type { AuthMe } from '@/lib/types'

type Status = 'idle' | 'loading' | 'ready' | 'error'

interface AuthzState {
  me: AuthMe | null
  /** 权限码集合（O(1) 判断）。超管同样把收到的码放进来，判断时另走 superAdmin 短路。 */
  permissions: Set<string>
  /** 用户拥有的菜单路由集合，路由守卫用。 */
  paths: Set<string>
  status: Status
  error: string | null
  setMe: (me: AuthMe) => void
  setStatus: (status: Status, error?: string | null) => void
  clear: () => void
}

function derive(me: AuthMe | null) {
  return {
    me,
    permissions: new Set(me?.permissions ?? []),
    paths: menuPaths(me?.menus),
  }
}

const cached = readAuthz()

/**
 * 授权快照：来自 GET /api/system/auth/me。
 * 由 <AuthzSync> 负责拉取（窗口聚焦 + 60 秒轮询），管理员改了角色菜单，
 * 用户不用重新登录，最迟一分钟内导航和按钮就会跟着变。
 */
export const useAuthzStore = create<AuthzState>((set) => ({
  ...derive(cached),
  status: cached ? 'ready' : 'idle',
  error: null,
  setMe: (me) => {
    writeAuthz(me)
    set({ ...derive(me), status: 'ready', error: null })
  },
  setStatus: (status, error = null) => set({ status, error }),
  clear: () => {
    writeAuthz(null)
    set({ ...derive(null), status: 'idle', error: null })
  },
}))

/** 返回一个判断函数，适合在循环或数组字面量里按权限过滤操作。 */
export function useCan(): (perm: string) => boolean {
  const permissions = useAuthzStore((state) => state.permissions)
  const superAdmin = useAuthzStore((state) => !!state.me?.superAdmin)
  return useCallback((perm: string) => superAdmin || permissions.has(perm), [permissions, superAdmin])
}

export function usePermission(perm: string): boolean {
  return useAuthzStore((state) => !!state.me?.superAdmin || state.permissions.has(perm))
}

export function useHasAny(perms: string[]): boolean {
  return useAuthzStore((state) => !!state.me?.superAdmin || perms.some((perm) => state.permissions.has(perm)))
}

export function useHasAll(perms: string[]): boolean {
  return useAuthzStore((state) => !!state.me?.superAdmin || perms.every((perm) => state.permissions.has(perm)))
}
