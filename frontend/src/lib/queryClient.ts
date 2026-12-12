import { QueryClient } from '@tanstack/react-query'

/** 全局唯一的 QueryClient。登出时需要清空缓存，避免下一个登录的用户看到上一个人的数据。 */
export const queryClient = new QueryClient({
  defaultOptions: {
    queries: { retry: 1, staleTime: 20_000, refetchOnWindowFocus: false },
  },
})
