import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { streamChat } from '../sse'

/** 把若干字符串片段包装成流式响应体，模拟网络把一个事件拆成多次到达。 */
function streamOf(chunks: string[], status = 200): Response {
  const encoder = new TextEncoder()
  const body = new ReadableStream<Uint8Array>({
    start(controller) {
      chunks.forEach((chunk) => controller.enqueue(encoder.encode(chunk)))
      controller.close()
    },
  })
  return new Response(body, { status, headers: { 'content-type': 'text/event-stream' } })
}

describe('streamChat', () => {
  const fetchMock = vi.fn<typeof fetch>()

  beforeEach(() => {
    localStorage.clear()
    vi.stubGlobal('fetch', fetchMock)
  })

  afterEach(() => {
    fetchMock.mockReset()
    vi.unstubAllGlobals()
  })

  async function collect(chunks: string[]) {
    fetchMock.mockResolvedValueOnce(streamOf(chunks))
    const events: Array<[string, Record<string, unknown>]> = []
    const onClose = vi.fn()
    await streamChat({ question: '年假几天' }, { onEvent: (name, data) => events.push([name, data]), onClose })
    return { events, onClose }
  }

  it('按空行切分事件，解析 event 名与 JSON 数据', async () => {
    const { events, onClose } = await collect([
      'event: meta\ndata: {"conversationId":"c1"}\n\n',
      'event: token\ndata: {"text":"年假"}\n\nevent: done\ndata: {}\n\n',
    ])
    expect(events).toEqual([
      ['meta', { conversationId: 'c1' }],
      ['token', { text: '年假' }],
      ['done', {}],
    ])
    expect(onClose).toHaveBeenCalledOnce()
  })

  it('一个事件被拆在多个网络包里也能拼回来（含中文多字节字符被切开）', async () => {
    const whole = 'event: token\ndata: {"text":"五天"}\n\n'
    const bytes = new TextEncoder().encode(whole)
    // 在"五"字（UTF-8 三个字节）的第 1 个字节之后切开
    const splitAt = new TextEncoder().encode(whole.slice(0, whole.indexOf('五'))).length + 1
    const body = new ReadableStream<Uint8Array>({
      start(controller) {
        controller.enqueue(bytes.slice(0, splitAt))
        controller.enqueue(bytes.slice(splitAt))
        controller.close()
      },
    })
    fetchMock.mockResolvedValueOnce(new Response(body, { status: 200 }))
    const events: Array<[string, Record<string, unknown>]> = []
    await streamChat({ question: 'q' }, { onEvent: (name, data) => events.push([name, data]) })
    expect(events).toEqual([['token', { text: '五天' }]])
  })

  it('CRLF 换行与多行 data 都按 SSE 规范处理', async () => {
    const { events } = await collect(['event: step\r\ndata: {"phase":\r\ndata: "tool"}\r\n\r\n'])
    expect(events).toEqual([['step', { phase: 'tool' }]])
  })

  it('不是 JSON 的 data 原样放在 value 里；流末尾没有空行的最后一个事件也不丢', async () => {
    const { events } = await collect(['data: plain text\n\n', 'event: done\ndata: {"ok":true}'])
    expect(events).toEqual([
      ['message', { value: 'plain text' }],
      ['done', { ok: true }],
    ])
  })

  it('401 时刷新令牌后重新发起流式请求', async () => {
    fetchMock
      .mockResolvedValueOnce(new Response('', { status: 401 }))
      .mockResolvedValueOnce(new Response(JSON.stringify({ code: 0, data: { accessToken: 'fresh', user: { id: 1 } } }), {
        status: 200,
        headers: { 'content-type': 'application/json' },
      }))
      .mockResolvedValueOnce(streamOf(['event: done\ndata: {}\n\n']))
    const events: string[] = []

    await streamChat({ question: 'q' }, { onEvent: (name) => events.push(name) })
    expect(events).toEqual(['done'])
    expect(fetchMock.mock.calls.map(([url]) => url)).toEqual(['/api/chat/stream', '/api/auth/refresh', '/api/chat/stream'])
  })

  it('服务端返回错误时抛出后端给的提示', async () => {
    fetchMock.mockResolvedValueOnce(new Response(JSON.stringify({ code: 42900, message: '你已有 2 个回答正在生成' }), {
      status: 429,
      headers: { 'content-type': 'application/json' },
    }))
    await expect(streamChat({ question: 'q' }, { onEvent: () => {} })).rejects.toMatchObject({
      message: '你已有 2 个回答正在生成',
      status: 429,
    })
  })

  it('用户取消（AbortError）视为正常结束，不报错', async () => {
    const abort = new DOMException('aborted', 'AbortError')
    const body = new ReadableStream<Uint8Array>({
      pull() {
        throw abort
      },
    })
    fetchMock.mockResolvedValueOnce(new Response(body, { status: 200 }))
    const onClose = vi.fn()
    const onError = vi.fn()
    await expect(streamChat({ question: 'q' }, { onEvent: () => {}, onClose, onError })).resolves.toBeUndefined()
    expect(onClose).toHaveBeenCalledOnce()
    expect(onError).not.toHaveBeenCalled()
  })
})
