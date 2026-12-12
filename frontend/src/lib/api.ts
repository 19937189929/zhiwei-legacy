import { download, request } from './http'
import type {
  AgentConfig,
  ProviderTestResult,
  WireApi,
  ApiToken,
  AuthMe,
  ChatMessage,
  Conversation,
  ConversationDetail,
  Dashboard,
  DeptNode,
  DeptPayload,
  DocumentHit,
  DocumentSummary,
  ExportTask,
  Feedback,
  HotDocument,
  KbScope,
  KbVisibility,
  KnowledgeBase,
  KnowledgeGap,
  LoginResponse,
  MenuNode,
  Notice,
  OperationLog,
  PageResult,
  QualityRow,
  Quota,
  QuotaOverview,
  RevisionTask,
  RoleDetail,
  RolePayload,
  RoleSummary,
  SecurityLevel,
  SystemUser,
  SystemUserQuery,
  Tenant,
  TenantCreatePayload,
  TenantUpdatePayload,
  UsageOverview,
  UserProfile,
} from './types'

/* ---------------- 认证 ---------------- */
export const authApi = {
  login: (tenantCode: string, username: string, password: string) =>
    request<LoginResponse>('/api/auth/login', { method: 'POST', body: { tenantCode, username, password } }),
  register: (payload: { tenantCode: string; username: string; password: string; nickname?: string; email?: string }) =>
    request<LoginResponse>('/api/auth/register', { method: 'POST', body: payload }),
  logout: () => request<void>('/api/auth/logout', { method: 'POST' }),
}

/* ---------------- 账号 ---------------- */
export const userApi = {
  me: () => request<UserProfile>('/api/users/me'),
  update: (payload: { nickname?: string; email?: string; avatar?: string }) =>
    request<UserProfile>('/api/users/me', { method: 'PUT', body: payload }),
  changePassword: (oldPassword: string, newPassword: string) =>
    request<void>('/api/users/me/password', { method: 'PUT', body: { oldPassword, newPassword } }),
  quota: () => request<Quota>('/api/quota'),
  tokens: () => request<ApiToken[]>('/api/users/me/tokens'),
  createToken: (name: string, expiresInDays?: number) =>
    request<{ token: string; view: ApiToken }>('/api/users/me/tokens', { method: 'POST', body: { name, expiresInDays } }),
  revokeToken: (id: string) => request<void>(`/api/users/me/tokens/${id}`, { method: 'DELETE' }),
}

/* ---------------- 知识库 ---------------- */
export const knowledgeApi = {
  list: (scope: KbScope = 'all') => request<KnowledgeBase[]>('/api/knowledge/bases', { query: { scope } }),
  create: (payload: { name: string; description?: string; visibility?: KbVisibility }) =>
    request<KnowledgeBase>('/api/knowledge/bases', { method: 'POST', body: payload }),
  setVisibility: (id: string, visibility: KbVisibility) =>
    request<void>(`/api/knowledge/bases/${id}/visibility`, { method: 'PUT', body: { visibility } }),
  get: (id: string) => request<KnowledgeBase>(`/api/knowledge/bases/${id}`),
  update: (id: string, payload: { name: string; description?: string }) =>
    request<KnowledgeBase>(`/api/knowledge/bases/${id}`, { method: 'PUT', body: payload }),
  remove: (id: string) => request<void>(`/api/knowledge/bases/${id}`, { method: 'DELETE' }),
}

/* ---------------- 文档 ---------------- */
export const documentApi = {
  /** 不传 kbId 时默认是自己上传的文档；scope = 'readable' 是可读的全部知识库里的文档 */
  list: (params: { page?: number; size?: number; kbId?: string; scope?: 'readable'; status?: string; keyword?: string }) =>
    request<PageResult<DocumentSummary>>('/api/knowledge/documents', { query: params }),
  upload: (kbId: string, file: File, options: { securityLevel?: SecurityLevel; replaceDocumentId?: string; expireAt?: string } = {}) => {
    const form = new FormData()
    form.append('file', file)
    if (options.securityLevel) form.append('securityLevel', String(options.securityLevel))
    if (options.replaceDocumentId) form.append('replaceDocumentId', options.replaceDocumentId)
    if (options.expireAt) form.append('expireAt', options.expireAt)
    return request<{ id: string; duplicated?: boolean; status?: string }>(
      `/api/knowledge/bases/${kbId}/documents`,
      { method: 'POST', body: form },
    )
  },
  remove: (id: string) => request<void>(`/api/knowledge/documents/${id}`, { method: 'DELETE' }),
  versions: (id: string) => request<DocumentSummary[]>(`/api/knowledge/documents/${id}/versions`),
  setExpiry: (id: string, expireAt: string | null) =>
    request<DocumentSummary>(`/api/knowledge/documents/${id}/expiry`, { method: 'PUT', body: { expireAt } }),
  setSecurityLevel: (id: string, level: SecurityLevel) =>
    request<DocumentSummary>(`/api/knowledge/documents/${id}/security-level`, { method: 'PUT', body: { level } }),
  /** 重新解析；加密 PDF 可同时提供打开密码（只存密文）。 */
  retry: (id: string, password?: string) =>
    request<void>(`/api/knowledge/documents/${id}/retry`, { method: 'POST', body: password ? { password } : {} }),
  download: (id: string, filename: string) =>
    download(`/api/knowledge/documents/${id}/download`, filename),
  // 预签名地址：浏览器直连对象存储下载，大文件不经过 Java 服务
  presignedUrl: (id: string) =>
    request<{ url: string }>(`/api/knowledge/documents/${id}/presigned-url`),
  search: (keyword: string, kbId?: string) =>
    request<DocumentHit[]>('/api/knowledge/search', { query: { keyword, kbId, limit: 8 } }),
}

/* ---------------- 知识运营：修订任务 · 知识缺口 ---------------- */
export const lifecycleApi = {
  tasks: (params: { page?: number; size?: number; status?: string; reason?: string }) =>
    request<PageResult<RevisionTask>>('/api/knowledge/tasks', { query: params }),
  myTasks: (params: { page?: number; size?: number; status?: string }) =>
    request<PageResult<RevisionTask>>('/api/knowledge/tasks/mine', { query: params }),
  transition: (id: string, status: 'IN_PROGRESS' | 'DONE' | 'CLOSED', resolution?: string) =>
    request<RevisionTask>(`/api/knowledge/tasks/${id}`, { method: 'PUT', body: { status, resolution } }),
  scan: () => request<Record<string, number>>('/api/knowledge/tasks/scan', { method: 'POST' }),
  gaps: (params: { page?: number; size?: number; status?: string; kbId?: string }) =>
    request<PageResult<KnowledgeGap>>('/api/knowledge/gaps', { query: params }),
  gapToTask: (id: string) => request<{ taskId: string }>(`/api/knowledge/gaps/${id}/task`, { method: 'POST' }),
  ignoreGap: (id: string) => request<void>(`/api/knowledge/gaps/${id}/ignore`, { method: 'PUT' }),
}

/* ---------------- 对话 ---------------- */
export const chatApi = {
  conversations: (params: { page?: number; size?: number; keyword?: string }) =>
    request<PageResult<Conversation>>('/api/conversations', { query: params }),
  create: (payload: { kbId?: string; title?: string; mode?: string }) =>
    request<Conversation>('/api/conversations', { method: 'POST', body: payload }),
  detail: (id: string) => request<ConversationDetail>(`/api/conversations/${id}`),
  rename: (id: string, title: string) =>
    request<void>(`/api/conversations/${id}`, { method: 'PUT', query: { title } }),
  remove: (id: string) => request<void>(`/api/conversations/${id}`, { method: 'DELETE' }),
  feedback: (messageId: string, rating: number, comment?: string) =>
    request<void>('/api/feedback', { method: 'POST', body: { messageId, rating, comment } }),
  usage: (days = 14) => request<UsageOverview>('/api/usage', { query: { days } }),
}

/* ---------------- 通知 ---------------- */
export const noticeApi = {
  page: (page = 1, size = 20, unread?: boolean) =>
    request<PageResult<Notice>>('/api/notifications', { query: { page, size, unread: unread || undefined } }),
  unreadCount: () => request<number>('/api/notifications/unread-count'),
  read: (id: string) => request<void>(`/api/notifications/${id}/read`, { method: 'PUT' }),
  readAll: () => request<void>('/api/notifications/read-all', { method: 'PUT' }),
}

/* ---------------- 运营后台 ---------------- */
export const adminApi = {
  dashboard: () => request<Dashboard>('/api/admin/dashboard'),

  documents: (page = 1, size = 20, status?: string, keyword?: string) =>
    request<PageResult<DocumentSummary>>('/api/admin/documents', { query: { page, size, status, keyword } }),
  reindex: (id: string) => request<unknown>(`/api/admin/documents/${id}/reindex`, { method: 'POST' }),
  reindexAll: () => request<{ total: number; succeeded: number; failed: number }>(
    '/api/admin/documents/reindex-all', { method: 'POST' },
  ),

  agentConfig: () => request<AgentConfig>('/api/admin/agent-config'),
  saveAgentConfig: (payload: {
    systemPrompt: string
    model: string
    temperature: number
    topP: number
    maxSteps: number
    topK: number
    enabledTools: string[]
    llmBaseUrl: string
    /** 留空表示保留已保存的密钥 */
    apiKey: string
    clearApiKey: boolean
    embeddingModel: string
    llmWireApi: WireApi
    /** 空串表示和对话用同一个服务 */
    embeddingBaseUrl: string
    /** 留空表示保留已保存的向量密钥 */
    embeddingApiKey: string
    clearEmbeddingApiKey: boolean
  }) => request<AgentConfig>('/api/admin/agent-config', { method: 'PUT', body: payload }),
  testProvider: (payload: {
    llmBaseUrl: string; apiKey: string; model: string; embeddingModel: string
    llmWireApi: WireApi; embeddingBaseUrl: string; embeddingApiKey: string
  }) =>
    request<ProviderTestResult>('/api/admin/agent-config/test', { method: 'POST', body: payload }),
  agentHistory: () => request<AgentConfig[]>('/api/admin/agent-config/history'),

  feedback: (page = 1, size = 20, handled?: boolean) =>
    request<PageResult<Feedback>>('/api/admin/feedback', { query: { page, size, handled } }),
  handleFeedback: (id: string, note: string) =>
    request<void>(`/api/admin/feedback/${id}/handle`, { method: 'PUT', body: { note } }),

  logs: (page = 1, size = 20) =>
    request<PageResult<OperationLog>>('/api/admin/logs', { query: { page, size } }),

  knowledgeQuality: (limit = 10) =>
    request<QualityRow[]>('/api/admin/knowledge/quality', { query: { limit } }),
  hotDocuments: (days = 7, limit = 10) =>
    request<HotDocument[]>('/api/admin/knowledge/hot', { query: { days, limit } }),

  exports: (page = 1, size = 20) =>
    request<PageResult<ExportTask>>('/api/admin/exports', { query: { page, size } }),
  createExport: (start?: string, end?: string) =>
    request<ExportTask>('/api/admin/exports', { method: 'POST', body: { start, end } }),
  downloadExport: (id: string) =>
    download(`/api/admin/exports/${id}/download`, `usage-report-${id}.csv`),
  presignedExport: (id: string) =>
    request<{ url: string }>(`/api/admin/exports/${id}/url`),
}

/* ---------------- 系统管理（多租户 · 组织 · 角色 · 菜单） ---------------- */
export const systemApi = {
  me: () => request<AuthMe>('/api/system/auth/me'),

  depts: () => request<DeptNode[]>('/api/system/depts'),
  createDept: (payload: DeptPayload) => request<{ id: string }>('/api/system/depts', { method: 'POST', body: payload }),
  updateDept: (id: string, payload: DeptPayload) => request<void>(`/api/system/depts/${id}`, { method: 'PUT', body: payload }),
  removeDept: (id: string) => request<void>(`/api/system/depts/${id}`, { method: 'DELETE' }),

  roles: () => request<RoleSummary[]>('/api/system/roles'),
  role: (id: string) => request<RoleDetail>(`/api/system/roles/${id}`),
  createRole: (payload: RolePayload) => request<{ id: string }>('/api/system/roles', { method: 'POST', body: payload }),
  updateRole: (id: string, payload: RolePayload) => request<void>(`/api/system/roles/${id}`, { method: 'PUT', body: payload }),
  removeRole: (id: string) => request<void>(`/api/system/roles/${id}`, { method: 'DELETE' }),
  setRoleMenus: (id: string, menuIds: string[]) =>
    request<void>(`/api/system/roles/${id}/menus`, { method: 'PUT', body: { menuIds } }),

  menus: () => request<MenuNode[]>('/api/system/menus'),
  updateMenu: (id: string, payload: { name: string; icon?: string | null; sort: number; visible: number; status: number }) =>
    request<void>(`/api/system/menus/${id}`, { method: 'PUT', body: payload }),

  users: (params: SystemUserQuery) =>
    request<PageResult<SystemUser>>('/api/system/users', { query: { ...params } }),
  createUser: (payload: { username: string; nickname: string; email?: string; password: string; deptId: string; roleIds: string[] }) =>
    request<{ id: string }>('/api/system/users', { method: 'POST', body: payload }),
  updateUser: (id: string, payload: { nickname?: string; email?: string; deptId?: string; status?: number }) =>
    request<void>(`/api/system/users/${id}`, { method: 'PUT', body: payload }),
  setUserRoles: (id: string, roleIds: string[]) =>
    request<void>(`/api/system/users/${id}/roles`, { method: 'PUT', body: { roleIds } }),
  /** 两项都按整体覆盖：null 表示不限。 */
  setUserQuota: (id: string, payload: { monthlyTokenLimit: number | null; storageLimitBytes: number | null }) =>
    request<void>(`/api/system/users/${id}/quota`, { method: 'PUT', body: payload }),
  resetPassword: (id: string, password: string) =>
    request<void>(`/api/system/users/${id}/password`, { method: 'PUT', body: { password } }),

  tenants: (page = 1, size = 10, keyword?: string) =>
    request<PageResult<Tenant>>('/api/system/tenants', { query: { page, size, keyword } }),
  createTenant: (payload: TenantCreatePayload) =>
    request<{ id: string }>('/api/system/tenants', { method: 'POST', body: payload }),
  updateTenant: (id: string, payload: TenantUpdatePayload) =>
    request<void>(`/api/system/tenants/${id}`, { method: 'PUT', body: payload }),
  setTenantStatus: (id: string, status: 0 | 1) =>
    request<void>(`/api/system/tenants/${id}/status`, { method: 'PUT', body: { status } }),

  quotaOverview: () => request<QuotaOverview>('/api/system/quota/overview'),
  setDeptQuota: (deptId: string, monthlyLimit: number | null) =>
    request<void>(`/api/system/quota/depts/${deptId}`, { method: 'PUT', body: { monthlyLimit } }),

  setTenantPool: (monthlyLimit: number | null) =>
    request<void>('/api/system/quota/tenant', { method: 'PUT', body: { monthlyLimit } }),

}

export type { ChatMessage }
