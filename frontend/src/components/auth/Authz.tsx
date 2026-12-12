import { useEffect, type ReactNode } from 'react'
import { Navigate, useLocation } from 'react-router-dom'
import { useQuery, useQueryClient } from '@tanstack/react-query'
import { RefreshCcw, ShieldAlert } from 'lucide-react'
import { systemApi } from '@/lib/api'
import { ApiError } from '@/lib/http'
import { firstPathOf, menusOfScope, resolveMenuPath } from '@/lib/menus'
import { useAuthStore } from '@/store/auth'
import { useAuthzStore, useCan } from '@/store/authz'
import { ForbiddenPage } from '@/pages/Forbidden'
import type { MenuScope } from '@/lib/types'

export const AUTHZ_QUERY_KEY = ['auth', 'me'] as const

/* ---------------- 同步授权快照 ---------------- */

function AuthzQuery() {
  const setMe = useAuthzStore((state) => state.setMe)
  const setStatus = useAuthzStore((state) => state.setStatus)
  const query = useQuery({
    queryKey: AUTHZ_QUERY_KEY,
    queryFn: systemApi.me,
    // 权限变更"立即生效"在服务端；前端靠聚焦刷新 + 60 秒轮询让导航、按钮跟上
    refetchOnWindowFocus: true,
    refetchInterval: 60_000,
    staleTime: 15_000,
    retry: 1,
  })

  useEffect(() => {
    if (query.data) setMe(query.data)
  }, [query.data, setMe])

  useEffect(() => {
    const hasSnapshot = !!useAuthzStore.getState().me
    if (query.isError && !hasSnapshot) {
      setStatus('error', query.error instanceof ApiError ? query.error.message : '权限信息加载失败')
    } else if (query.isPending && !hasSnapshot) {
      setStatus('loading')
    }
  }, [query.isError, query.isPending, query.error, setStatus])

  return null
}

/** 已登录时挂载授权查询；以用户 ID 作 key，换账号会重新挂载、重新拉取。 */
export function AuthzSync() {
  const userId = useAuthStore((state) => state.user?.id)
  return userId ? <AuthzQuery key={userId} /> : null
}

/* ---------------- 按钮级权限 ---------------- */

/**
 * 按权限码渲染子节点。
 * - perm：必须拥有该权限
 * - any：拥有其中任意一个
 * - all：全部拥有
 */
export function Can({
  perm,
  any,
  all,
  fallback = null,
  children,
}: {
  perm?: string
  any?: string[]
  all?: string[]
  fallback?: ReactNode
  children: ReactNode
}) {
  const can = useCan()
  const ok = (!perm || can(perm)) && (!any || any.some(can)) && (!all || all.every(can))
  return <>{ok ? children : fallback}</>
}

/* ---------------- 路由守卫 ---------------- */

function AuthzLoading() {
  return (
    <div style={{ display: 'grid', placeItems: 'center', minHeight: '60vh' }}>
      <span className="btn__spinner" style={{ color: 'var(--jade)', width: 22, height: 22 }} />
    </div>
  )
}

function AuthzError({ message }: { message: string }) {
  const queryClient = useQueryClient()
  const logout = useAuthStore((state) => state.logout)
  return (
    <main style={{ minHeight: '100vh', display: 'grid', placeItems: 'center', padding: 24 }}>
      <div className="card card--pad" style={{ maxWidth: 420, textAlign: 'center' }}>
        <span className="modal__icon modal__icon--danger" style={{ margin: '0 auto 14px' }}><ShieldAlert /></span>
        <h2 style={{ fontSize: 'var(--t-h2)' }}>无法加载权限信息</h2>
        <p style={{ marginTop: 8, color: 'var(--ink-3)', fontSize: 13.5 }}>{message}</p>
        <div style={{ display: 'flex', gap: 10, justifyContent: 'center', marginTop: 20 }}>
          <button className="btn btn--ghost pressable" onClick={() => void logout().then(() => window.location.assign('/login'))}>
            重新登录
          </button>
          <button className="btn btn--primary pressable" onClick={() => void queryClient.refetchQueries({ queryKey: AUTHZ_QUERY_KEY })}>
            <RefreshCcw />
            重试
          </button>
        </div>
      </div>
    </main>
  )
}

/** 等授权快照就绪再渲染子节点。 */
export function AwaitAuthz({ children }: { children: ReactNode }) {
  const me = useAuthzStore((state) => state.me)
  const status = useAuthzStore((state) => state.status)
  const error = useAuthzStore((state) => state.error)
  if (me) return <>{children}</>
  if (status === 'error') return <AuthzError message={error ?? '请稍后重试'} />
  return <AuthzLoading />
}

const SHELL_SCOPES: Record<'user' | 'admin', MenuScope[]> = {
  user: ['WORKSPACE'],
  admin: ['CONSOLE', 'PLATFORM'],
}

/**
 * 外壳级守卫：用户在该外壳下一个菜单都没有时，不渲染外壳。
 * 工作台没有菜单但有控制台菜单 → 去控制台；都没有 → 403。
 */
export function ShellGate({ variant, children }: { variant: 'user' | 'admin'; children: ReactNode }) {
  const me = useAuthzStore((state) => state.me)
  return (
    <AwaitAuthz>
      {me && menusOfScope(me.menus, SHELL_SCOPES[variant]).length === 0 ? (
        variant === 'user' && firstPathOf(me.menus, SHELL_SCOPES.admin) ? (
          <Navigate to={firstPathOf(me.menus, SHELL_SCOPES.admin)!} replace />
        ) : (
          <ForbiddenPage home={defaultHome(me.menus)} />
        )
      ) : (
        children
      )}
    </AwaitAuthz>
  )
}

/**
 * 页面级守卫：地址归到最近的菜单路由，菜单不在用户的菜单树里就 403。
 * 外壳根路径（/app、/admin）没有权限时跳到该外壳的第一个菜单。
 */
export function RouteGate({ variant, children }: { variant: 'user' | 'admin'; children: ReactNode }) {
  const location = useLocation()
  const me = useAuthzStore((state) => state.me)
  const paths = useAuthzStore((state) => state.paths)
  const target = resolveMenuPath(location.pathname, paths)
  if (!me || !target || paths.has(target)) return <>{children}</>
  const root = variant === 'admin' ? '/admin' : '/app'
  if (target === root) {
    const first = firstPathOf(me.menus, SHELL_SCOPES[variant])
    if (first && first !== root) return <Navigate to={first} replace />
  }
  return <ForbiddenPage embedded home={defaultHome(me.menus)} />
}

/** 登录后 / 访问 "/" 时的默认落点：优先工作台，其次控制台。 */
export function defaultHome(menus: Parameters<typeof firstPathOf>[0]): string {
  return firstPathOf(menus, SHELL_SCOPES.user) ?? firstPathOf(menus, SHELL_SCOPES.admin) ?? '/forbidden'
}

export function HomeRedirect() {
  const user = useAuthStore((state) => state.user)
  const me = useAuthzStore((state) => state.me)
  if (!user) return <Navigate to="/login" replace />
  return <AwaitAuthz>{me && <Navigate to={defaultHome(me.menus)} replace />}</AwaitAuthz>
}
