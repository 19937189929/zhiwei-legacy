import { lazy, Suspense, useEffect, type ReactNode } from 'react'
import { BrowserRouter, Navigate, Route, Routes, useNavigate } from 'react-router-dom'
import { QueryClientProvider } from '@tanstack/react-query'
import { toast, Toaster } from 'sonner'
import { AppShell } from '@/components/layout/AppShell'
import { AuthzSync, HomeRedirect, ShellGate } from '@/components/auth/Authz'
import { TooltipProvider } from '@/components/ui/Controls'
import { queryClient } from '@/lib/queryClient'
import { importWithReload } from '@/lib/staleBuild'
import { useAuthStore } from '@/store/auth'
import { AuthPage } from '@/pages/Auth'
import { NotFoundPage } from '@/pages/NotFound'
import { ForbiddenPage } from '@/pages/Forbidden'

// 页面按需加载；发布新版本后旧分包会被删除，加载失败时刷新一次拿新版本（见 lib/staleBuild）
const WorkbenchPage = lazy(importWithReload(() => import('@/pages/user/Workbench').then((m) => ({ default: m.WorkbenchPage }))))
const KnowledgeListPage = lazy(importWithReload(() => import('@/pages/user/KnowledgeList').then((m) => ({ default: m.KnowledgeListPage }))))
const KnowledgeDetailPage = lazy(importWithReload(() => import('@/pages/user/KnowledgeDetail').then((m) => ({ default: m.KnowledgeDetailPage }))))
const ChatPage = lazy(importWithReload(() => import('@/pages/user/Chat').then((m) => ({ default: m.ChatPage }))))
const UsagePage = lazy(importWithReload(() => import('@/pages/user/Usage').then((m) => ({ default: m.UsagePage }))))
const NotificationsPage = lazy(importWithReload(() => import('@/pages/user/Notifications').then((m) => ({ default: m.NotificationsPage }))))
const ProfilePage = lazy(importWithReload(() => import('@/pages/user/Profile').then((m) => ({ default: m.ProfilePage }))))
const AdminDashboardPage = lazy(importWithReload(() => import('@/pages/admin/Dashboard').then((m) => ({ default: m.AdminDashboardPage }))))
const AdminDeptsPage = lazy(importWithReload(() => import('@/pages/admin/Depts').then((m) => ({ default: m.AdminDeptsPage }))))
const AdminUsersPage = lazy(importWithReload(() => import('@/pages/admin/Users').then((m) => ({ default: m.AdminUsersPage }))))
const AdminRolesPage = lazy(importWithReload(() => import('@/pages/admin/Roles').then((m) => ({ default: m.AdminRolesPage }))))
const AdminMenusPage = lazy(importWithReload(() => import('@/pages/admin/Menus').then((m) => ({ default: m.AdminMenusPage }))))
const AdminTenantsPage = lazy(importWithReload(() => import('@/pages/admin/Tenants').then((m) => ({ default: m.AdminTenantsPage }))))
const AdminDocumentsPage = lazy(importWithReload(() => import('@/pages/admin/Documents').then((m) => ({ default: m.AdminDocumentsPage }))))
const AdminAgentPage = lazy(importWithReload(() => import('@/pages/admin/AgentConfig').then((m) => ({ default: m.AdminAgentPage }))))
const AdminFeedbackPage = lazy(importWithReload(() => import('@/pages/admin/Feedback').then((m) => ({ default: m.AdminFeedbackPage }))))
const AdminExportsPage = lazy(importWithReload(() => import('@/pages/admin/Exports').then((m) => ({ default: m.AdminExportsPage }))))
const AdminLogsPage = lazy(importWithReload(() => import('@/pages/admin/Logs').then((m) => ({ default: m.AdminLogsPage }))))
const AdminQuotaPage = lazy(importWithReload(() => import('@/pages/admin/Quota').then((m) => ({ default: m.AdminQuotaPage }))))
const AdminTasksPage = lazy(importWithReload(() => import('@/pages/admin/Tasks').then((m) => ({ default: m.AdminTasksPage }))))
const MyTasksPage = lazy(importWithReload(() => import('@/pages/admin/Tasks').then((m) => ({ default: m.MyTasksPage }))))
const AdminGapsPage = lazy(importWithReload(() => import('@/pages/admin/Gaps').then((m) => ({ default: m.AdminGapsPage }))))

/**
 * http 层在刷新令牌失败时广播 auth:expired，这里统一回到登录页；
 * 企业被停用 / 到期时广播 auth:tenant-disabled，提示后同样登出。
 */
function SessionWatcher() {
  const clear = useAuthStore((state) => state.clear)
  const navigate = useNavigate()
  useEffect(() => {
    const expired = () => {
      clear()
      navigate('/login', { replace: true })
    }
    const disabled = (event: Event) => {
      const message = (event as CustomEvent<string>).detail
      toast.error(message || '所在企业已停用或服务已到期，请联系管理员')
      expired()
    }
    window.addEventListener('auth:expired', expired)
    window.addEventListener('auth:tenant-disabled', disabled)
    return () => {
      window.removeEventListener('auth:expired', expired)
      window.removeEventListener('auth:tenant-disabled', disabled)
    }
  }, [clear, navigate])
  return null
}

/** 只校验登录态；页面级权限由 ShellGate / RouteGate 依据菜单判断。 */
function RequireAuth({ children }: { children: ReactNode }) {
  const user = useAuthStore((state) => state.user)
  if (!user) return <Navigate to="/login" replace />
  return <>{children}</>
}

function PageFallback() {
  return (
    <div style={{ display: 'grid', placeItems: 'center', minHeight: '40vh' }}>
      <span className="btn__spinner" style={{ color: 'var(--jade)', width: 22, height: 22 }} />
    </div>
  )
}

export default function App() {
  return (
    <QueryClientProvider client={queryClient}>
      <TooltipProvider>
        <BrowserRouter future={{ v7_startTransition: true, v7_relativeSplatPath: true }}>
          <SessionWatcher />
          <AuthzSync />
          <Suspense fallback={<PageFallback />}>
          <Routes>
            <Route path="/" element={<HomeRedirect />} />
            <Route path="/login" element={<AuthPage initialMode="login" />} />
            <Route path="/register" element={<AuthPage initialMode="register" />} />
            <Route path="/forbidden" element={<RequireAuth><ForbiddenPage home="/forbidden" /></RequireAuth>} />

            <Route path="/app" element={<RequireAuth><ShellGate variant="user"><AppShell variant="user" /></ShellGate></RequireAuth>}>
              <Route index element={<WorkbenchPage />} />
              <Route path="chat" element={<ChatPage />} />
              <Route path="chat/:conversationId" element={<ChatPage />} />
              <Route path="knowledge" element={<KnowledgeListPage />} />
              <Route path="knowledge/:id" element={<KnowledgeDetailPage />} />
              <Route path="usage" element={<UsagePage />} />
              <Route path="tasks" element={<MyTasksPage />} />
              <Route path="notifications" element={<NotificationsPage />} />
              <Route path="profile" element={<ProfilePage />} />
            </Route>

            <Route path="/admin" element={<RequireAuth><ShellGate variant="admin"><AppShell variant="admin" /></ShellGate></RequireAuth>}>
              <Route index element={<AdminDashboardPage />} />
              <Route path="depts" element={<AdminDeptsPage />} />
              <Route path="users" element={<AdminUsersPage />} />
              <Route path="roles" element={<AdminRolesPage />} />
              <Route path="menus" element={<AdminMenusPage />} />
              <Route path="documents" element={<AdminDocumentsPage />} />
              <Route path="feedback" element={<AdminFeedbackPage />} />
              <Route path="exports" element={<AdminExportsPage />} />
              <Route path="logs" element={<AdminLogsPage />} />
              <Route path="tenants" element={<AdminTenantsPage />} />
              <Route path="agent" element={<AdminAgentPage />} />
              <Route path="quota" element={<AdminQuotaPage />} />
              <Route path="tasks" element={<AdminTasksPage />} />
              <Route path="gaps" element={<AdminGapsPage />} />
            </Route>

            <Route path="*" element={<NotFoundPage />} />
          </Routes>
          </Suspense>
        </BrowserRouter>
        <Toaster position="top-center" richColors closeButton duration={3200} />
      </TooltipProvider>
    </QueryClientProvider>
  )
}
