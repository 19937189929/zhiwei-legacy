import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { ApiError, TENANT_DISABLED, request } from '../http'

/** 构造一个 fetch 的 Response：JSON 包体 + 可选响应头。 */
function json(status: number, body: unknown, headers: Record<string, string> = {}): Response {
  return new Response(JSON.stringify(body), {
    status,
    headers: { 'content-type': 'application/json', ...headers },
  })
}

const ok = (data: unknown) => json(200, { code: 0, message: 'ok', data })

describe('request', () => {
  const fetchMock = vi.fn<typeof fetch>()

  beforeEach(() => {
    localStorage.clear()
    vi.stubGlobal('fetch', fetchMock)
  })

  afterEach(() => {
    fetchMock.mockReset()
    vi.unstubAllGlobals()
  })

  it('解开后端的统一包体，带上本地令牌', async () => {
    localStorage.setItem('zhiwei.token', 'access-1')
    fetchMock.mockResolvedValueOnce(ok({ id: 7 }))

    await expect(request<{ id: number }>('/api/users/me')).resolves.toEqual({ id: 7 })
    const [, init] = fetchMock.mock.calls[0]
    expect((init?.headers as Record<string, string>).Authorization).toBe('Bearer access-1')
  })

  it('查询参数里的空值不拼进地址', async () => {
    fetchMock.mockResolvedValueOnce(ok([]))
    await request('/api/knowledge/bases', { query: { page: 1, keyword: '', kbId: undefined, mine: false } })
    expect(fetchMock.mock.calls[0][0]).toBe('/api/knowledge/bases?page=1&mine=false')
  })

  it('业务码非 0 时抛出带业务码的 ApiError', async () => {
    fetchMock.mockResolvedValueOnce(json(200, { code: 40001, message: '名称重复', data: null }))
    const error = await request('/api/x').catch((e) => e)
    expect(error).toBeInstanceOf(ApiError)
    expect(error).toMatchObject({ message: '名称重复', code: 40001, status: 200 })
  })

  it('429 没有业务信息时，按 Retry-After 提示等待时间', async () => {
    fetchMock.mockResolvedValueOnce(new Response('', { status: 429, headers: { 'Retry-After': '5' } }))
    await expect(request('/api/x')).rejects.toMatchObject({ message: '请求过于频繁，请 5 秒后再试', status: 429 })
  })

  it('503 给出熔断保护的提示', async () => {
    fetchMock.mockResolvedValueOnce(new Response('', { status: 503 }))
    await expect(request('/api/x')).rejects.toMatchObject({ message: '服务繁忙，已触发保护，请稍后重试' })
  })

  it('401 时刷新令牌后用新令牌重试一次', async () => {
    localStorage.setItem('zhiwei.token', 'expired')
    fetchMock
      .mockResolvedValueOnce(json(401, { code: 40100, message: '未登录', data: null }))
      .mockResolvedValueOnce(ok({ accessToken: 'fresh', user: { id: 1 } }))
      .mockResolvedValueOnce(ok('done'))

    await expect(request('/api/usage/summary')).resolves.toBe('done')
    expect(fetchMock.mock.calls.map(([url]) => url)).toEqual(['/api/usage/summary', '/api/auth/refresh', '/api/usage/summary'])
    const retryHeaders = fetchMock.mock.calls[2][1]?.headers as Record<string, string>
    expect(retryHeaders.Authorization).toBe('Bearer fresh')
    expect(localStorage.getItem('zhiwei.token')).toBe('fresh')
  })

  it('同时有多个请求 401：只刷新一次令牌', async () => {
    let refreshCalls = 0
    fetchMock.mockImplementation(async (input) => {
      const url = String(input)
      if (url === '/api/auth/refresh') {
        refreshCalls += 1
        await new Promise((resolve) => setTimeout(resolve, 10))
        return ok({ accessToken: 'fresh', user: { id: 1 } })
      }
      return localStorage.getItem('zhiwei.token') === 'fresh' ? ok(url) : json(401, { code: 40100, message: '', data: null })
    })

    const results = await Promise.all([
      request('/api/a', { method: 'POST' }),
      request('/api/b', { method: 'POST' }),
      request('/api/c', { method: 'POST' }),
    ])
    expect(results).toEqual(['/api/a', '/api/b', '/api/c'])
    expect(refreshCalls).toBe(1)
  })

  it('刷新失败时派发 auth:expired，让外壳跳回登录页', async () => {
    const expired = vi.fn()
    window.addEventListener('auth:expired', expired)
    fetchMock
      .mockResolvedValueOnce(json(401, { code: 40100, message: '登录已失效', data: null }))
      .mockResolvedValueOnce(json(401, { code: 40100, message: '', data: null }))

    await expect(request('/api/x')).rejects.toMatchObject({ status: 401 })
    expect(expired).toHaveBeenCalled()
    window.removeEventListener('auth:expired', expired)
  })

  it('企业被停用（40302）时派发 auth:tenant-disabled 并带上提示', async () => {
    const disabled = vi.fn()
    window.addEventListener('auth:tenant-disabled', disabled)
    fetchMock.mockResolvedValueOnce(json(403, { code: TENANT_DISABLED, message: '企业已停用', data: null }))

    await expect(request('/api/x')).rejects.toMatchObject({ code: TENANT_DISABLED })
    expect((disabled.mock.calls[0][0] as CustomEvent).detail).toBe('企业已停用')
    window.removeEventListener('auth:tenant-disabled', disabled)
  })

  it('同一时刻对同一地址的重复 GET 只发一次请求，写请求不合并', async () => {
    fetchMock.mockImplementation(async () => ok({ n: 1 }))
    await Promise.all([request('/api/kb'), request('/api/kb'), request('/api/kb')])
    expect(fetchMock).toHaveBeenCalledTimes(1)

    await Promise.all([request('/api/kb', { method: 'POST' }), request('/api/kb', { method: 'POST' })])
    expect(fetchMock).toHaveBeenCalledTimes(3)
  })

  it('网络断开时给出可读的提示', async () => {
    fetchMock.mockRejectedValueOnce(new TypeError('Failed to fetch'))
    await expect(request('/api/x')).rejects.toMatchObject({ message: '网络连接失败，请检查服务是否可用' })
  })
})
