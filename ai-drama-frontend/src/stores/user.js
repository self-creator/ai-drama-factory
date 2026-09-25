import { defineStore } from 'pinia'
import { authApi } from '@/api/auth'
import { getToken, setToken, clearToken } from '@/utils/http'

/**
 * 当前用户。token 落 localStorage，刷新后靠 /auth/me 恢复。
 */
export const useUserStore = defineStore('user', {
  state: () => ({
    user: null,
    loaded: false, // 是否已尝试过恢复会话
  }),

  getters: {
    isLoggedIn: (s) => !!s.user,
    isAdmin: (s) => s.user?.role === 'ADMIN',
    role: (s) => s.user?.role || null,
    credits: (s) => s.user?.credits ?? 0,
    displayName: (s) => s.user?.displayName || s.user?.username || '未登录',
    /** 姓名首字，做头像占位 */
    initial: (s) => (s.user?.displayName || s.user?.username || '?').slice(0, 1),
  },

  actions: {
    async login(username, password) {
      const data = await authApi.login({ username, password })
      setToken(data.token)
      this.user = data.user
      this.loaded = true
      return data.user
    },

    async register(payload) {
      const data = await authApi.register(payload)
      setToken(data.token)
      this.user = data.user
      this.loaded = true
      return data.user
    },

    /** 刷新当前用户（余额等会变）。silent：未登录不报错。 */
    async fetchMe() {
      if (!getToken()) {
        this.user = null
        this.loaded = true
        return null
      }
      try {
        this.user = await authApi.me()
        return this.user
      } catch {
        this.user = null
        return null
      } finally {
        this.loaded = true
      }
    },

    logout() {
      clearToken()
      this.user = null
    },
  },
})
