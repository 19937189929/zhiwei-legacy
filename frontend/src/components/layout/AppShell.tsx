import { useCallback, useEffect, useMemo, useState, type ComponentType } from 'react'
import { NavLink, Outlet, useLocation, useNavigate } from 'react-router-dom'
import { AnimatePresence, motion } from 'framer-motion'
import { useQuery } from '@tanstack/react-query'
import clsx from 'clsx'
import {
  ArrowLeftRight,
  Bell,
  Building2,
  ChevronRight,
  ChevronsLeft,
  ChevronsRight,
  Library,
  LogOut,
  MoreHorizontal,
  Plus,
  Search,
  UserRound,
} from 'lucide-react'
import { BrandWordmark } from '@/components/brand/BrandMark'
import { DropdownMenu } from '@/components/ui/DropdownMenu'
import { RouteGate } from '@/components/auth/Authz'
import { CommandPalette, type CommandEntry } from './CommandPalette'
import { menuIcon } from './menuIcons'
import { useAuthStore } from '@/store/auth'
import { useAuthzStore, useCan } from '@/store/authz'
import { noticeApi, userApi } from '@/lib/api'
import { formatCompact, formatPercent, initialOf } from '@/lib/format'
import { dataScopeLabel, directoriesOf, firstPathOf, resolveMenuPath, sortMenus } from '@/lib/menus'
import { pageVariants, spring } from '@/lib/motion'
import { useHotkey, usePersistentFlag } from '@/hooks/useUi'
import type { MenuNode } from '@/lib/types'

interface NavDef {
  to: string
  label: string
  icon: ComponentType<{ className?: string }>
  end?: boolean
  badge?: number
}

interface NavSection {
  key: string
  label: string
  items: NavDef[]
}

const SHELL_ROOTS = new Set(['/app', '/admin'])

function toNav(menu: MenuNode): NavDef {
  const path = menu.path as string
  return { to: path, label: menu.name, icon: menuIcon(menu.icon), end: SHELL_ROOTS.has(path) }
}

/** 目录 → 侧栏分组；目录下只取类型为菜单、带路由的节点（按钮不会出现在 auth/me 的菜单树里）。 */
function buildSections(menus: MenuNode[] | undefined, scopes: MenuNode['scope'][]): NavSection[] {
  return directoriesOf(menus, scopes)
    .map((dir) => {
      const items = dir.type === 'M' && dir.path
        ? [toNav(dir)]
        : sortMenus(dir.children).filter((child) => child.type === 'M' && child.path).map(toNav)
      return { key: dir.id, label: dir.name, items }
    })
    .filter((section) => section.items.length > 0)
}

/**
 * 应用外壳：浮动侧边栏 + 毛玻璃顶栏 + 页面过渡。
 * 用户端浅色、运营端夜色，结构完全一致，只切主题 class。
 * 导航完全来自 /api/system/auth/me 的菜单树：管理员调整角色菜单后，下一次轮询就会生效。
 */
export function AppShell({ variant }: { variant: 'user' | 'admin' }) {
  const admin = variant === 'admin'
  const location = useLocation()
  const navigate = useNavigate()
  const { user, setUser, logout } = useAuthStore()
  const me = useAuthzStore((state) => state.me)
  const paths = useAuthzStore((state) => state.paths)
  const can = useCan()
  const [mini, setMini] = usePersistentFlag(`zhiwei.sidebar.${variant}`, false)
  const [paletteOpen, setPaletteOpen] = useState(false)
  useHotkey('k', useCallback(() => setPaletteOpen((open) => !open), []))

  // Radix 的弹层通过 Portal 挂到 body 上，脱离了 .app 容器，
  // 所以主题 class 也要挂到 <html>，否则后台的弹窗、下拉会是浅色。
  useEffect(() => {
    document.documentElement.classList.toggle('theme-night', admin)
    return () => document.documentElement.classList.remove('theme-night')
  }, [admin])

  const meQuery = useQuery({ queryKey: ['me'], queryFn: userApi.me, staleTime: 300_000, retry: false })
  useEffect(() => {
    if (meQuery.data) setUser(meQuery.data)
  }, [meQuery.data, setUser])

  const hasNotices = paths.has('/app/notifications')
  const unreadQuery = useQuery({
    queryKey: ['notices', 'unread'],
    queryFn: noticeApi.unreadCount,
    enabled: !admin && hasNotices,
    refetchInterval: 60_000,
    retry: false,
  })
  const quotaQuery = useQuery({ queryKey: ['quota'], queryFn: userApi.quota, enabled: !admin, retry: false })

  const sections = useMemo(() => {
    const built = buildSections(me?.menus, admin ? ['CONSOLE', 'PLATFORM'] : ['WORKSPACE'])
    return built.map((section) => ({
      ...section,
      items: section.items.map((item) => (item.to === '/app/notifications' ? { ...item, badge: unreadQuery.data ?? 0 } : item)),
    }))
  }, [me?.menus, admin, unreadQuery.data])
  const nav = useMemo(() => sections.flatMap((section) => section.items), [sections])

  const currentPath = resolveMenuPath(location.pathname, paths)
  const current = nav.find((item) => item.to === currentPath)

  const consoleHome = firstPathOf(me?.menus, ['CONSOLE', 'PLATFORM'])
  const workspaceHome = firstPathOf(me?.menus, ['WORKSPACE'])
  const canChat = paths.has('/app/chat') && can('chat:message:send')
  const canCreateKb = paths.has('/app/knowledge') && can('knowledge:base:create')
  const hasProfile = paths.has('/app/profile')

  const onLogout = async () => {
    await logout()
    navigate('/login', { replace: true })
  }

  const commands: CommandEntry[] = useMemo(() => {
    const pages = nav.map((item) => ({
      id: item.to,
      label: item.label,
      group: '页面',
      icon: <item.icon />,
      to: item.to,
    }))
    const actions: CommandEntry[] = []
    if (admin && workspaceHome) actions.push({ id: 'switch', label: '切换到工作台', group: '操作', icon: <ArrowLeftRight />, to: workspaceHome })
    if (!admin && consoleHome) actions.push({ id: 'switch', label: '切换到运营控制台', group: '操作', icon: <ArrowLeftRight />, to: consoleHome })
    if (!admin && canChat) actions.push({ id: 'new-chat', label: '开始新对话', group: '操作', icon: <Plus />, to: '/app/chat', hint: '对话' })
    if (!admin && canCreateKb) actions.push({ id: 'new-kb', label: '新建知识库', group: '操作', icon: <Library />, to: '/app/knowledge?create=1' })
    if (hasProfile) actions.push({ id: 'profile', label: '账号设置', group: '操作', icon: <UserRound />, to: '/app/profile' })
    return [...pages, ...actions, { id: 'logout', label: '退出登录', group: '操作', icon: <LogOut />, run: onLogout }]
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [nav, admin, workspaceHome, consoleHome, canChat, canCreateKb, hasProfile])

  const quota = quotaQuery.data
  const usedPercent = formatPercent(quota?.usedTokens ?? 0, quota?.monthlyLimit ?? 0)
  const displayName = user?.nickname || user?.username || '访客'
  const roleNames = me?.superAdmin ? '平台超级管理员' : (me?.roles ?? []).map((role) => role.name).join('、') || '成员'
  const tenantName = me?.tenant?.name ?? user?.tenantName ?? ''
  const deptChain = (me?.deptChain ?? []).join(' / ')

  return (
    <div className={clsx('app', admin && 'theme-night', mini && 'is-mini')}>
      <aside className={clsx('sidebar', mini && 'is-mini')}>
        <div className="sidebar__brand">
          <NavLink to={(admin ? consoleHome : workspaceHome) ?? '/'} aria-label="知微首页">
            <BrandWordmark tone={admin ? 'dark' : 'light'} />
          </NavLink>
          <button className="sidebar__collapse" onClick={() => setMini(!mini)} aria-label={mini ? '展开侧栏' : '收起侧栏'}>
            {mini ? <ChevronsRight /> : <ChevronsLeft />}
          </button>
        </div>

        <div className="sidebar__scroll">
          {sections.map((section) => (
            <div key={section.key}>
              <div className="sidebar__section">{admin ? section.label : '工作区'}</div>
              <nav className="sidebar__nav" aria-label={section.label}>
                {section.items.map((item) => {
                  const active = item === current
                  return (
                    <NavLink key={item.to} to={item.to} end={item.end} className={clsx('nav-item', active && 'is-active')} title={item.label}>
                      <span className="nav-item__hover" />
                      {active && (
                        <>
                          <motion.span layoutId={`nav-pill-${variant}`} className="nav-item__pill" transition={spring.pop} />
                          <motion.span layoutId={`nav-bar-${variant}`} className="nav-item__bar" transition={spring.pop} />
                        </>
                      )}
                      <item.icon />
                      <span className="nav-item__label">{item.label}</span>
                      {!!item.badge && <span className="nav-item__badge">{item.badge > 99 ? '99+' : item.badge}</span>}
                    </NavLink>
                  )
                })}
              </nav>
            </div>
          ))}
        </div>

        <div className="sidebar__spacer" />

        {!admin && quota && quota.monthlyLimit == null && (
          <div className="sidebar__card">
            <div className="sidebar__card-label">
              <span>本月已用</span>
              <span>{quota.period}</span>
            </div>
            <div className="sidebar__card-value num">
              {formatCompact(quota.usedTokens)}
              <small>tokens · 不限额</small>
            </div>
          </div>
        )}
        {!admin && quota && quota.monthlyLimit != null && (
          <div className="sidebar__card">
            <div className="sidebar__card-label">
              <span>本月剩余额度</span>
              <span>{quota.period}</span>
            </div>
            <div className="sidebar__card-value num">
              {formatCompact(quota.remaining ?? 0)}
              <small>tokens</small>
            </div>
            <div className="sidebar__meter">
              <motion.span
                initial={{ width: 0 }}
                animate={{ width: `${Math.max(2, 100 - usedPercent)}%` }}
                transition={{ duration: 1.1, ease: [0.16, 1, 0.3, 1], delay: 0.2 }}
              />
            </div>
          </div>
        )}
        {admin && (
          <div className="sidebar__card">
            <div className="sidebar__card-label">
              <span>当前企业</span>
              <span>{me?.tenant?.code ?? ''}</span>
            </div>
            <div className="sidebar__card-value" style={{ fontSize: 16 }}>{tenantName || '—'}</div>
            <div className="sidebar__card-label" style={{ marginTop: 6 }}>
              数据范围 · {me?.superAdmin ? '全平台' : dataScopeLabel(me?.dataScope)}
            </div>
          </div>
        )}

        <DropdownMenu
          align="start"
          trigger={
            <button className="user-chip">
              <span className="avatar">{initialOf(displayName)}</span>
              <span className="user-chip__text">
                <strong>{displayName}</strong>
                <span title={roleNames}>{roleNames}</span>
              </span>
              <MoreHorizontal className="user-chip__more" />
            </button>
          }
          header={
            <div className="user-pop">
              <div className="user-pop__tenant"><Building2 />{tenantName || '—'}</div>
              {deptChain && <div className="user-pop__dept">{deptChain}</div>}
              <div className="user-pop__roles">
                {me?.superAdmin && <span className="badge badge--pending">超级管理员</span>}
                {(me?.roles ?? []).map((role) => (
                  <span key={role.id} className="badge badge--info">{role.name}</span>
                ))}
              </div>
            </div>
          }
          actions={[
            ...(hasProfile ? [{ label: '账号设置', icon: <UserRound />, onSelect: () => navigate('/app/profile') }] : []),
            ...(admin && workspaceHome ? [{ label: '前往工作台', icon: <ArrowLeftRight />, onSelect: () => navigate(workspaceHome) }] : []),
            ...(!admin && consoleHome ? [{ label: '运营控制台', icon: <ArrowLeftRight />, onSelect: () => navigate(consoleHome) }] : []),
            { label: '退出登录', icon: <LogOut />, danger: true, separatorBefore: true, onSelect: onLogout },
          ]}
        />
      </aside>

      <div className="main">
        <header className="topbar">
          <div className="topbar__crumbs">
            <span>{admin ? '运营' : '知微'}</span>
            <ChevronRight />
            <strong>{current?.label ?? '详情'}</strong>
          </div>
          <div className="topbar__spacer" />
          {tenantName && (
            <span className="tenant-chip" title={deptChain || tenantName}>
              <Building2 />
              <span>{tenantName}</span>
            </span>
          )}
          <button className="search-trigger" onClick={() => setPaletteOpen(true)}>
            <Search />
            <span>搜索页面或操作</span>
            <kbd>Ctrl K</kbd>
          </button>
          {!admin && hasNotices && (
            <NavLink to="/app/notifications" className="icon-btn" aria-label="通知">
              <Bell />
              {!!unreadQuery.data && <span className="icon-btn__dot" />}
            </NavLink>
          )}
          {!admin && canChat && (
            <NavLink to="/app/chat" className="btn btn--primary btn--sm pressable" style={{ height: 40, padding: '0 16px' }}>
              <Plus />
              新对话
            </NavLink>
          )}
          {!admin && consoleHome && (
            <NavLink to={consoleHome} className="btn btn--ghost btn--sm pressable" style={{ height: 40 }} title="切换到运营控制台">
              <ArrowLeftRight />
              控制台
            </NavLink>
          )}
        </header>

        <AnimatePresence mode="wait">
          <motion.main
            key={location.pathname.split('/').slice(0, 3).join('/')}
            className="content"
            variants={pageVariants}
            initial="initial"
            animate="enter"
            exit="exit"
          >
            <RouteGate variant={variant}>
              <Outlet />
            </RouteGate>
          </motion.main>
        </AnimatePresence>
      </div>

      <nav className="mobile-nav" aria-label="底部导航">
        {nav.slice(0, 5).map((item) => {
          const active = item === current
          return (
            <NavLink key={item.to} to={item.to} end={item.end} className={clsx('mobile-nav__item', active && 'is-active')}>
              {active && <motion.span layoutId={`mobile-pill-${variant}`} className="mobile-nav__pill" transition={spring.pop} />}
              <item.icon />
              {item.label}
            </NavLink>
          )
        })}
      </nav>

      <CommandPalette open={paletteOpen} onOpenChange={setPaletteOpen} entries={commands} />
    </div>
  )
}
