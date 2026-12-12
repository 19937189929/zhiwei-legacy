import { create } from 'zustand'
import { authApi } from '@/lib/api'
import { queryClient } from '@/lib/queryClient'
import { clearSession, readUser, writeSession, writeUser } from '@/lib/session'
import type { LoginResponse, UserProfile } from '@/lib/types'
import { useAuthzStore } from './authz'

interface AuthState {
  user: UserProfile | null
  setSession: (payload: LoginResponse) => void
  setUser: (user: UserProfile) => void
  logout: () => Promise<void>
  clear: () => void
}

/** 清掉本地会话、授权快照与全部查询缓存，避免下一个登录的人看到上一个人的数据。 */
function resetLocal() {
  clearSession()
  useAuthzStore.getState().clear()
  queryClient.clear()
}

export const useAuthStore = create<AuthState>((set) => ({
  user: readUser(),
  setSession: ({ accessToken, user }) => {
    // 换账号登录：先丢掉上一位用户的授权与缓存
    useAuthzStore.getState().clear()
    queryClient.clear()
    writeSession(accessToken, user)
    set({ user })
  },
  setUser: (user) => {
    writeUser(user)
    set({ user })
  },
  logout: async () => {
    try {
      await authApi.logout()
    } catch {
      // 令牌本身会被服务端吊销；请求失败也要清理本地状态
    }
    resetLocal()
    set({ user: null })
  },
  clear: () => {
    resetLocal()
    set({ user: null })
  },
}))
