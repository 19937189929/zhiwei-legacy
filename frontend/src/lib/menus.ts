import type { DataScope, KbVisibility, MenuNode, MenuScope } from './types'

/** 外壳根路径：只做精确匹配，不能当作其他路由的前缀（否则 /app/usage 会被 /app 放行）。 */
const SHELL_ROOTS = new Set(['/app', '/admin'])

/**
 * 前端已实现的全部菜单路由（与 App.tsx 的路由一一对应，新增页面时两处一起改）。用途：
 * 1. 把带参数的地址归到所属菜单：/app/knowledge/123 → /app/knowledge；
 * 2. 路由守卫判断"这是一个菜单页"——不在这里的地址会被当成未知地址直接放行给路由，
 *    用户没有该菜单时就不会显示 403。
 */
export const KNOWN_MENU_PATHS = [
  '/app',
  '/app/chat',
  '/app/knowledge',
  '/app/usage',
  '/app/notifications',
  '/app/profile',
  '/app/tasks',
  '/admin',
  '/admin/depts',
  '/admin/users',
  '/admin/roles',
  '/admin/menus',
  '/admin/documents',
  '/admin/feedback',
  '/admin/exports',
  '/admin/logs',
  '/admin/quota',
  '/admin/tasks',
  '/admin/gaps',
  '/admin/tenants',
  '/admin/agent',
]

export function sortMenus<T extends { sort: number }>(nodes: T[] | undefined): T[] {
  return [...(nodes ?? [])].sort((a, b) => a.sort - b.sort)
}

/** 深度优先展开菜单树（保持 sort 顺序）。 */
export function flattenMenus(nodes: MenuNode[] | undefined): MenuNode[] {
  const out: MenuNode[] = []
  const walk = (list: MenuNode[] | undefined) => {
    sortMenus(list).forEach((node) => {
      out.push(node)
      walk(node.children)
    })
  }
  walk(nodes)
  return out
}

/** 菜单（类型 M）的路由集合。 */
export function menuPaths(nodes: MenuNode[] | undefined): Set<string> {
  return new Set(
    flattenMenus(nodes)
      .filter((node) => node.type === 'M' && node.path)
      .map((node) => node.path as string),
  )
}

/** 把地址归到最近的菜单路由；不属于任何菜单时返回 null（交给 404）。 */
export function resolveMenuPath(pathname: string, extra?: Iterable<string>): string | null {
  const clean = pathname.length > 1 ? pathname.replace(/\/+$/, '') : pathname
  const candidates = new Set([...KNOWN_MENU_PATHS, ...(extra ?? [])])
  let best: string | null = null
  candidates.forEach((path) => {
    const hit = clean === path || (!SHELL_ROOTS.has(path) && clean.startsWith(`${path}/`))
    if (hit && (!best || path.length > best.length)) best = path
  })
  return best
}

/** 某些 scope 下用户拥有的菜单（按目录、菜单的 sort 顺序）。 */
export function menusOfScope(nodes: MenuNode[] | undefined, scopes: MenuScope[]): MenuNode[] {
  return flattenMenus(nodes).filter((node) => node.type === 'M' && node.path && scopes.includes(node.scope))
}

export function firstPathOf(nodes: MenuNode[] | undefined, scopes: MenuScope[]): string | null {
  return menusOfScope(nodes, scopes)[0]?.path ?? null
}

/** 根据目录 scope 分组（目录本身的 scope 决定它出现在哪个外壳）。 */
export function directoriesOf(nodes: MenuNode[] | undefined, scopes: MenuScope[]): MenuNode[] {
  return sortMenus(nodes).filter((node) => scopes.includes(node.scope))
}

/* ---------------- 标签 ---------------- */

export const DATA_SCOPE_OPTIONS: Array<{ value: DataScope; label: string; hint: string }> = [
  { value: 'ALL', label: '全部数据', hint: '全企业' },
  { value: 'DEPT_AND_CHILD', label: '本部门及以下', hint: '含下级部门' },
  { value: 'DEPT', label: '仅本部门', hint: '不含下级' },
  { value: 'CUSTOM', label: '自定义部门', hint: '下方勾选' },
  { value: 'SELF', label: '仅本人', hint: '只看自己' },
]

export function dataScopeLabel(scope?: string | null): string {
  return DATA_SCOPE_OPTIONS.find((item) => item.value === scope)?.label ?? scope ?? '—'
}

export const VISIBILITY_OPTIONS: Array<{ value: KbVisibility; label: string; hint: string }> = [
  { value: 'PRIVATE', label: '仅自己', hint: '只有你能浏览、检索与绑定对话' },
  { value: 'DEPT', label: '部门可见', hint: '所属部门及其下级部门的成员可读' },
  { value: 'TENANT', label: '全公司', hint: '企业内所有成员可读' },
]

export function visibilityLabel(value?: string | null): string {
  return VISIBILITY_OPTIONS.find((item) => item.value === value)?.label ?? '仅自己'
}

export const MENU_TYPE_LABEL: Record<string, string> = { D: '目录', M: '菜单', B: '按钮' }

export const MENU_SCOPE_LABEL: Record<string, string> = {
  WORKSPACE: '工作台',
  CONSOLE: '控制台',
  PLATFORM: '平台',
}
