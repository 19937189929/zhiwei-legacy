import { ApiError, refreshSession } from './http'
import { readToken } from './session'

export type StreamEventName =
  | 'meta'
  | 'token'
  | 'step'
  | 'citations'
  | 'usage'
  | 'done'
  | 'error'
  | string

export interface ChatStreamPayload {
  conversationId?: string
  kbId?: string
  mode?: string
  question: string
}

interface StreamCallbacks {
  onEvent: (event: StreamEventName, data: Record<string, unknown>) => void
  onError?: (error: Error) => void
  onClose?: () => void
  signal?: AbortSignal
}

async function postStream(payload: ChatStreamPayload, callbacks: StreamCallbacks, retried = false): Promise<void> {
  const token = readToken()
  const response = await fetch('/api/chat/stream', {
    method: 'POST',
    headers: {
      'Content-Type': 'application/json',
      Accept: 'text/event-stream',
      ...(token ? { Authorization: `Bearer ${token}` } : {}),
    },
    body: JSON.stringify(payload),
    credentials: 'include',
    signal: callbacks.signal,
  })

  if (response.status === 401 && !retried) {
    const refreshed = await refreshSession()
    if (refreshed) return postStream(payload, callbacks, true)
    window.dispatchEvent(new Event('auth:expired'))
    throw new ApiError('登录已失效，请重新登录', 40100, 401)
  }

  if (!response.ok) {
    let message = `请求失败（${response.status}）`
    try {
      const data = await response.json()
      message = data.message ?? message
    } catch {
      // 非 JSON 错误响应
    }
    throw new ApiError(message, -1, response.status)
  }
  if (!response.body) throw new ApiError('浏览器不支持流式响应')

  const reader = response.body.getReader()
  const decoder = new TextDecoder('utf-8')
  let buffer = ''

  const parseBlock = (block: string) => {
    let eventName = 'message'
    const dataLines: string[] = []
    block.split('\n').forEach((line) => {
      if (line.startsWith('event:')) eventName = line.slice(6).trim()
      else if (line.startsWith('data:')) dataLines.push(line.slice(5).trimStart())
    })
    if (!dataLines.length) return
    const raw = dataLines.join('\n')
    let data: Record<string, unknown> = { value: raw }
    try {
      data = JSON.parse(raw)
    } catch {
      // 保留原始字符串
    }
    callbacks.onEvent(eventName, data)
  }

  try {
    while (true) {
      const { done, value } = await reader.read()
      if (done) break
      buffer += decoder.decode(value, { stream: true }).replace(/\r\n/g, '\n')
      let index = buffer.indexOf('\n\n')
      while (index >= 0) {
        const block = buffer.slice(0, index).trim()
        buffer = buffer.slice(index + 2)
        if (block) parseBlock(block)
        index = buffer.indexOf('\n\n')
      }
    }
    if (buffer.trim()) parseBlock(buffer)
    callbacks.onClose?.()
  } catch (error) {
    if ((error as Error).name === 'AbortError') {
      callbacks.onClose?.()
      return
    }
    callbacks.onError?.(error as Error)
    throw error
  }
}

export function streamChat(payload: ChatStreamPayload, callbacks: StreamCallbacks): Promise<void> {
  return postStream(payload, callbacks)
}
