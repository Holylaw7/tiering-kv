import { defineStore } from 'pinia'
import { authApi } from '@/api'
import { TOKEN_KEY, USER_KEY } from '@/api/http'
import type { UserView } from '@/api/types'

function readUser(): UserView | null {
  const raw = localStorage.getItem(USER_KEY)
  if (!raw) return null
  try {
    return JSON.parse(raw) as UserView
  } catch {
    return null
  }
}

export const useAuthStore = defineStore('auth', {
  state: () => ({
    token: localStorage.getItem(TOKEN_KEY) ?? '',
    user: readUser(),
    hydrated: false
  }),
  getters: {
    isLoggedIn: (state) => !!state.token || !!state.user,
    isAdmin: (state) => state.user?.role === 'ADMIN',
    canOperate: (state) => state.user?.role === 'ADMIN' || state.user?.role === 'OPS',
    isOidcUser: (state) => state.user?.authSource === 'OIDC',
    displayName: (state) => state.user?.nickname || state.user?.username || '未登录'
  },
  actions: {
    async login(username: string, password: string) {
      const data = await authApi.login(username, password)
      this.token = data.token
      this.user = data.user
      this.hydrated = true
      localStorage.setItem(TOKEN_KEY, data.token)
      localStorage.setItem(USER_KEY, JSON.stringify(data.user))
      return data
    },
    async hydrateFromCookie() {
      if (this.hydrated) return
      try {
        this.user = await authApi.probeSession()
      } catch {
        // 无有效 HttpOnly 会话 Cookie 时保持未登录，交由路由守卫跳转至登录页
      } finally {
        this.hydrated = true
      }
    },
    async refresh() {
      if (!this.token && !this.user) return
      try {
        this.user = await authApi.me()
        if (this.token) {
          localStorage.setItem(USER_KEY, JSON.stringify(this.user))
        }
      } catch {
        this.logout()
      }
    },
    logout() {
      this.token = ''
      this.user = null
      this.hydrated = false
      localStorage.removeItem(TOKEN_KEY)
      localStorage.removeItem(USER_KEY)
    },
    async logoutAndRevoke() {
      if (this.token || this.user) {
        try {
          await authApi.logout()
        } catch {
          // 令牌已失效或网络异常时仍保证本地会话清理
        }
      }
      this.logout()
    }
  }
})
