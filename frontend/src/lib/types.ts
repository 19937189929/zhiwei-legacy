/** 旧版粗粒度角色，仅用于展示兼容；授权一律以 /api/system/auth/me 的权限码与菜单为准。 */
export type Role = 'USER' | 'ADMIN'

export interface UserProfile {
  id: string
  username: string
  nickname: string
  email?: string | null
  avatar?: string | null
  role?: Role
  status: number
  createdAt: string
  tenantId?: string
  tenantName?: string
}

export interface LoginResponse {
  accessToken: string
  expiresIn: number
  user: UserProfile
}

export interface Quota {
  period: string
  /** null 表示不限；0 表示提问已被企业管理员暂停。 */
  monthlyLimit: number | null
  usedTokens: number
  /** 不限时为 null。 */
  remaining: number | null
  /** null 表示不限。 */
  storageLimitBytes?: number | null
  usedStorageBytes?: number
  storageRemaining?: number | null
}

/** 个人访问令牌（MCP 接入）。原文只在创建时返回一次。 */
export interface ApiToken {
  id: string
  name: string
  tokenPrefix: string
  expiresAt: string | null
  lastUsedAt: string | null
  createdAt: string
}

export interface PageResult<T> {
  records: T[]
  total: number
  page: number
  size: number
}

export type KbVisibility = 'PRIVATE' | 'DEPT' | 'TENANT'
export type KbScope = 'all' | 'mine' | 'shared'

export interface KnowledgeBase {
  id: string
  name: string
  description?: string | null
  documentCount: number
  createdAt: string
  updatedAt: string
  visibility?: KbVisibility
  deptId?: string | null
  deptName?: string | null
  ownerId?: string | null
  ownerName?: string | null
  mine?: boolean
  /** 当前用户能否编辑 / 删除 / 上传 / 删文档；缺省按可编辑处理（兼容旧接口）。 */
  editable?: boolean
}

export type DocumentStatus = 'PENDING' | 'PROCESSING' | 'READY' | 'FAILED' | 'SUPERSEDED'

/** 1 公开 · 2 内部 · 3 机密。 */
export type SecurityLevel = 1 | 2 | 3

export interface DocumentSummary {
  id: string
  knowledgeBaseId: string
  knowledgeBaseName: string
  ownerId: string
  title: string
  fileName: string
  fileType: string
  fileSize: number
  status: DocumentStatus
  securityLevel: SecurityLevel
  chunkCount: number
  charCount: number
  attempts: number
  errorMessage?: string | null
  createdAt: string
  indexedAt?: string | null
  citeCount: number
  negCount: number
  versionNo?: number | null
  versionGroupId?: string | null
  expireAt?: string | null
  /** 解析进度，只在排队 / 解析中且 AI 服务上报过时有值。 */
  progress?: ParseProgress | null
  /** PDF 设置了打开密码、还没提供或提供的不对，重新解析时需要填写密码。 */
  needsPassword?: boolean
}

export interface ParseProgress {
  /** download / extract / ocr / chunk / embed / index */
  stage: string
  percent: number
  detail: string
  /** 最近一次上报时间（epoch 毫秒） */
  updatedAt: number
}

export type AgentMode = 'QA' | 'ANALYZE' | 'REPORT'

export interface Conversation {
  id: string
  kbId?: string | null
  title: string
  mode: AgentMode
  messageCount: number
  lastMessageAt?: string | null
  createdAt: string
  archived?: boolean
}

export interface Citation {
  documentId: string
  title: string
  snippet: string
  score: number
}

export type MessageStatus = 'STREAMING' | 'DONE' | 'FAILED'

export interface ChatMessage {
  id: string
  role: 'user' | 'assistant'
  content: string
  status: MessageStatus
  citations: Citation[]
  tokensIn: number
  tokensOut: number
  latencyMs: number
  model?: string | null
  errorMessage?: string | null
  feedbackRating: number
  createdAt: string
}

export interface ConversationDetail {
  conversation: Conversation
  messages: ChatMessage[]
}

export interface UsagePoint {
  date: string
  messages: number
  tokensIn: number
  tokensOut: number
}

export interface UsageOverview {
  messages: number
  tokensIn: number
  tokensOut: number
  points: UsagePoint[]
}

export interface Notice {
  id: string
  type: string
  title: string
  content: string
  read: boolean
  createdAt: string
}

export interface Feedback {
  id: string
  messageId: string
  conversationId: string
  userId: string
  username: string
  rating: number
  comment?: string | null
  question: string
  answerPreview: string
  handled: boolean
  handleNote?: string | null
  createdAt: string
  handledAt?: string | null
}

export interface ChatDailyPoint {
  date: string
  conversations: number
  messages: number
  tokensIn: number
  tokensOut: number
}

export interface Dashboard {
  totalUsers: number
  newUsers7d: number
  activeUsers30d: number
  knowledgeBases: number
  documents: number
  readyDocuments: number
  failedDocuments: number
  chunks: number
  totalConversations: number
  totalMessages: number
  tokensIn: number
  tokensOut: number
  negativeFeedback: number
  avgLatencyMs: number
  series: ChatDailyPoint[]
  warnings: string[]
}

export interface AgentConfig {
  version: number
  systemPrompt: string
  model: string
  temperature: number
  topP: number
  maxSteps: number
  topK: number
  enabledTools: string[]
  updatedBy?: number | null
  createdAt: string
  /** 是否已接入模型服务（地址、密钥、对话模型都已填写）；否则为离线模式。 */
  online: boolean
  /** 保存时已通知立即生效的 AI 实例数；查询时为空。 */
  notifiedInstances?: number | null
  /** 保存时在线的 AI 实例数；查询时为空。 */
  totalInstances?: number | null
  /** 模型接口地址；为空表示未接入（离线模式）。 */
  llmBaseUrl?: string | null
  /** 是否保存了 API 密钥；密钥原文从不返回。 */
  apiKeySet: boolean
  /** 密钥掩码，如 sk-…a1b2。 */
  apiKeyHint: string
  /** 已保存的密钥能否解密；false 时需要重新填写。 */
  apiKeyReadable: boolean
  embeddingModel?: string | null
  /** 对话接口协议：chat = Chat Completions，responses = OpenAI Responses。 */
  llmWireApi: WireApi
  /** 向量接口地址；为空表示和对话用同一个服务。 */
  embeddingBaseUrl?: string | null
  embeddingApiKeySet: boolean
  embeddingApiKeyHint: string
  embeddingApiKeyReadable: boolean
}

export type WireApi = 'chat' | 'responses'

export interface ProviderProbe {
  ok: boolean
  /** 没有测试（例如没填向量模型，使用内置离线向量）；error 里是说明。 */
  skipped?: boolean
  model?: string
  reply?: string
  dim?: number
  latencyMs?: number
  error?: string
}

/** 模型服务连通性测试结果。 */
export interface ProviderTestResult {
  baseUrl: string
  chatModel: string
  /** 当前选择的对话接口协议 */
  wireApi: WireApi
  embeddingModel: string
  /** 实际使用的向量接口地址（没有单独填写时等于对话地址） */
  embeddingBaseUrl: string
  keyError: string
  offline: boolean
  /** 当前选择的协议的测试结果 */
  chat: ProviderProbe
  /** 两种协议各自的测试结果；没有填全对话配置时不测 */
  protocols?: Record<WireApi, ProviderProbe>
  /** 两种都通时更快的那一种 */
  recommendedWireApi?: WireApi
  embedding: ProviderProbe
}

export interface OperationLog {
  id: string
  operatorId?: number | null
  operatorName?: string | null
  action: string
  target?: string | null
  detail?: string | null
  ip?: string | null
  createdAt: string
}

export interface ExportTask {
  id: string
  type: string
  status: 'PENDING' | 'RUNNING' | 'DONE' | 'FAILED'
  errorMessage?: string | null
  createdAt: string
  finishedAt?: string | null
}

export interface QualityRow {
  documentId: string
  knowledgeBaseId: string
  knowledgeBaseName: string
  title: string
  citeCount: number
  negCount: number
  negativeRate: number
  lastCitedAt?: string | null
}

export interface HotDocument {
  documentId: string
  title: string
  citations: number
}

export interface DocumentHit {
  documentId: string
  knowledgeBaseId: string
  title: string
  snippet: string
  score: number
}

/* ================= 多租户 · 组织 · 角色 · 菜单 ================= */

export type MenuType = 'D' | 'M' | 'B'
export type MenuScope = 'WORKSPACE' | 'CONSOLE' | 'PLATFORM'
export type DataScope = 'ALL' | 'DEPT_AND_CHILD' | 'DEPT' | 'CUSTOM' | 'SELF'

export interface MenuNode {
  id: string
  parentId: string
  name: string
  type: MenuType
  path?: string | null
  icon?: string | null
  perm?: string | null
  scope: MenuScope
  sort: number
  visible?: number
  status?: number
  children?: MenuNode[]
}

export interface RoleBrief {
  id: string
  code: string
  name: string
}

export interface TenantBrief {
  id: string
  code: string
  name: string
  expireAt?: string | null
}

export interface AuthMe {
  user: {
    id: string
    username: string
    nickname: string
    email?: string | null
    tenantId: string
    deptId?: string | null
  }
  tenant: TenantBrief
  deptChain: string[]
  roles: RoleBrief[]
  superAdmin: boolean
  dataScope: DataScope
  /** 可见的最高文档密级。 */
  maxSecurityLevel: SecurityLevel
  permissions: string[]
  menus: MenuNode[]
}

export interface DeptNode {
  id: string
  parentId: string
  name: string
  sort: number
  leaderId?: string | null
  leaderName?: string | null
  status: number
  memberCount: number
  children?: DeptNode[]
}

export interface DeptPayload {
  parentId: string
  name: string
  sort: number
  leaderId?: string | null
  status?: number
}

export interface RoleSummary {
  id: string
  code: string
  name: string
  dataScope: DataScope
  maxSecurityLevel: SecurityLevel
  builtIn: boolean
  status: number
  sort: number
  remark?: string | null
  userCount: number
}

export interface RoleDetail extends RoleSummary {
  menuIds: string[]
  deptIds: string[]
}

export interface RolePayload {
  code: string
  name: string
  dataScope: DataScope
  deptIds?: string[]
  maxSecurityLevel: SecurityLevel
  status: number
  sort: number
  remark?: string
}

export interface SystemUser {
  id: string
  username: string
  nickname: string
  email?: string | null
  deptId?: string | null
  deptName?: string | null
  status: number
  roles: RoleBrief[]
  /** null 表示不限；0 表示暂停提问。 */
  monthlyTokenLimit: number | null
  usedTokens: number
  /** null 表示不限。 */
  storageLimitBytes: number | null
  usedStorageBytes: number
  lastLoginAt?: string | null
  createdAt: string
}

export interface SystemUserQuery {
  page?: number
  size?: number
  keyword?: string
  deptId?: string
  roleId?: string
  status?: number | string
}

export interface Tenant {
  id: string
  code: string
  name: string
  status: number
  expireAt?: string | null
  contactName?: string | null
  contactPhone?: string | null
  allowRegister: number | boolean
  userCount: number
  createdAt: string
}

export interface TenantCreatePayload {
  code: string
  name: string
  expireAt?: string
  contactName?: string
  contactPhone?: string
  adminUsername: string
  adminPassword: string
  adminNickname?: string
}

export interface TenantUpdatePayload {
  name: string
  expireAt?: string | null
  contactName?: string
  contactPhone?: string
  allowRegister: number
}

/* ================= 额度池（企业内部管控） ================= */

/** 企业总池；unlimited 为 true 时 limit 为 0。 */
export interface PoolView {
  limit: number
  used: number
  unlimited: boolean
  percent: number
}

export interface DeptQuotaNode {
  id: string
  parentId: string
  name: string
  /** null 表示没有单独限制。 */
  limit?: number | null
  /** 本部门及全部下级部门本月用量之和。 */
  used: number
  percent?: number | null
  children?: DeptQuotaNode[]
}

export interface QuotaOverview {
  period: string
  tenant: PoolView
  depts: DeptQuotaNode[]
  /** 操作人所在部门：不能给自己的部门调额度。 */
  selfDeptId?: string | null
}

/* ================= 修订任务 · 知识缺口 ================= */

export type TaskStatus = 'OPEN' | 'IN_PROGRESS' | 'DONE' | 'CLOSED'
export type TaskReason = 'NEGATIVE_FEEDBACK' | 'EXPIRING' | 'EXPIRED' | 'KNOWLEDGE_GAP' | string

export interface RevisionTask {
  id: string
  kbId: string
  kbName?: string | null
  documentId?: string | null
  documentTitle?: string | null
  gapId?: string | null
  title: string
  reason: TaskReason
  detail?: string | null
  status: TaskStatus
  assigneeId?: string | null
  assigneeName?: string | null
  dueAt?: string | null
  overdue: boolean
  escalated: boolean
  resolution?: string | null
  createdAt: string
  finishedAt?: string | null
}

export type GapStatus = 'OPEN' | 'TASKED' | 'IGNORED' | string

export interface KnowledgeGap {
  id: string
  kbId: string
  kbName?: string | null
  question: string
  reason: 'NO_HIT' | 'NEGATIVE' | string
  askCount: number
  status: GapStatus
  taskId?: string | null
  firstAskedAt: string
  lastAskedAt: string
}
