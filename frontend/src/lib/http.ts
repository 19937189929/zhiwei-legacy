import type { LoginResponse } from './types'
import { readToken, writeSession } from './session'

interface Envelope<T> {
  code: number
  message: string
  data: T
  traceId?: string
}

export class ApiError extends Error {
  code: number
  status: number

  constructor(message: string, code = -1, status = 0) {
    super(message)
    this.name = 'ApiError'
    this.code = code
    this.status = status
  }
}

type RequestOptions = {
  method?: string
  body?: unknown
  query?: Record<string, string | number | boolean | null | undefined>
  signal?: AbortSignal
  headers?: Record<string, string>
}

/** 与后端 ErrorCode 对齐的业务码。 */
export const TENANT_DISABLED = 40302
export const FORBIDDEN = 40300

let refreshPromise: Promise<boolean> | null = null

export async function refreshSession(): Promise<boolean> {
  if (!refreshPromise) {
    refreshPromise = (async () => {
      try {
        const response = await fetch('/api/auth/refresh', {
          method: 'POST',
          credentials: 'include',
          headers: { Accept: 'application/json' },
        })
        if (!response.ok) return false
        const envelope = (await response.json()) as Envelope<LoginResponse>
        if (envelope.code !== 0 || !envelope.data?.accessToken) return false
        writeSession(envelope.data.accessToken, envelope.data.user)
        return true
      } catch {
        return false
      } finally {
        refreshPromise = null
      }
    })()
  }
  return refreshPromise
}

function buildUrl(path: string, query?: RequestOptions['query']): string {
  if (!query) return path
  const params = new URLSearchParams()
  Object.entries(query).forEach(([key, value]) => {
    if (value !== undefined && value !== null && value !== '') params.set(key, String(value))
  })
  const suffix = params.toString()
  return suffix ? `${path}?${suffix}` : path
}

async function rawRequest<T>(path: string, options: RequestOptions, retried = false): Promise<T> {
  const headers: Record<string, string> = {
    Accept: 'application/json',
    ...options.headers,
  }
  const token = readToken()
  if (token) headers.Authorization = `Bearer ${token}`

  let body: BodyInit | undefined
  if (options.body instanceof FormData) {
    body = options.body
  } else if (options.body !== undefined) {
    headers['Content-Type'] = 'application/json'
    body = JSON.stringify(options.body)
  }

  let response: Response
  try {
    response = await fetch(buildUrl(path, options.query), {
      method: options.method ?? 'GET',
      headers,
      body,
      credentials: 'include',
      signal: options.signal,
    })
  } catch (error) {
    if ((error as Error).name === 'AbortError') throw error
    throw new ApiError('网络连接失败，请检查服务是否可用')
  }

  if (response.status === 401 && !retried && !path.startsWith('/api/auth/')) {
    const refreshed = await refreshSession()
    if (refreshed) return rawRequest<T>(path, options, true)
    window.dispatchEvent(new Event('auth:expired'))
  }

  const contentType = response.headers.get('content-type') ?? ''
  const payload = contentType.includes('application/json') ? await response.json() : null

  if (!response.ok) {
    // 429（Nginx / 网关 / 服务限流）与 503（熔断降级）给出可操作的提示，带上服务端建议的等待时间
    const retryAfter = response.headers.get('Retry-After')
    const fallbackMessage = response.status === 429
      ? `请求过于频繁${retryAfter ? `，请 ${retryAfter} 秒后再试` : '，请稍后再试'}`
      : response.status === 503 ? '服务繁忙，已触发保护，请稍后重试' : `请求失败（${response.status}）`
    const message = (payload as Envelope<unknown> | null)?.message || fallbackMessage
    const code = (payload as Envelope<unknown> | null)?.code ?? -1
    if (response.status === 401) window.dispatchEvent(new Event('auth:expired'))
    // 企业被停用 / 到期：网关对该租户所有令牌返回 40302，统一登出并提示
    if (code === TENANT_DISABLED && !path.startsWith('/api/auth/')) {
      window.dispatchEvent(new CustomEvent('auth:tenant-disabled', { detail: message }))
    }
    throw new ApiError(message, code, response.status)
  }
  if (payload && typeof payload === 'object' && 'code' in payload) {
    const envelope = payload as Envelope<T>
    if (envelope.code !== 0) throw new ApiError(envelope.message, envelope.code, response.status)
    return envelope.data
  }
  return payload as T
}

/**
 * 进行中的 GET 请求表：同一时刻对同一 URL 的重复 GET 共用一个 Promise。
 * 这是抗压链路在浏览器端的第一道：多个组件同时挂载、用户连点刷新时，只有一个请求真正发出。
 * 写请求（POST/PUT/DELETE）不合并，它们不是幂等的。
 */
const inflight = new Map<string, Promise<unknown>>()

export function request<T>(path: string, options: RequestOptions = {}): Promise<T> {
  const method = (options.method ?? 'GET').toUpperCase()
  if (method !== 'GET' || options.signal) return rawRequest<T>(path, options)
  const key = buildUrl(path, options.query)
  const existing = inflight.get(key)
  if (existing) return existing as Promise<T>
  const pending = rawRequest<T>(path, options).finally(() => inflight.delete(key))
  inflight.set(key, pending)
  return pending
}

export async function download(path: string, filename: string): Promise<void> {
  const token = readToken()
  const response = await fetch(path, {
    headers: token ? { Authorization: `Bearer ${token}` } : undefined,
    credentials: 'include',
  })
  if (response.status === 401) {
    const refreshed = await refreshSession()
    if (refreshed) return download(path, filename)
  }
  if (!response.ok) throw new ApiError('文件下载失败', -1, response.status)
  const blob = await response.blob()
  const url = URL.createObjectURL(blob)
  const anchor = document.createElement('a')
  anchor.href = url
  anchor.download = filename
  anchor.click()
  URL.revokeObjectURL(url)
}
