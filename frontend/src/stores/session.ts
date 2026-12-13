import { defineStore } from 'pinia'
import * as authApi from '@/api/auth'

export const useSessionStore = defineStore('session', {
  state: () => ({
    username: '',
    displayName: '',
    role: '',
    csrf: '',
    generation: 0,
    signingIn: false,
  }),
  getters: {
    isLoggedIn: (state) => !!state.username,
    isAdmin: (state) => state.role === 'ADMIN',
  },
  actions: {
    async login(username: string, password: string) {
      // 同一用户名重新登录也必须隔离；不能沿用上一会话的 CSRF 或探测结果。
      if (this.signingIn) throw new Error('正在登录，请稍候')
      this.clear()
      this.signingIn = true
      const generation = this.generation
      try {
        const csrf = await authApi.login(username, password)
        if (generation !== this.generation) throw new Error('登录状态已变化，请重试')
        this.csrf = csrf ?? ''
        if (!await this.refresh(username.trim())) throw new Error('登录后无法读取会话信息')
      } finally {
        if (generation === this.generation) this.signingIn = false
      }
    },
    async refresh(expectedUser?: string): Promise<boolean> {
      const generation = this.generation
      if (this.signingIn && expectedUser === undefined) return false
      const info = await authApi.fetchSession()
      if (generation !== this.generation) return false
      if (!info || (expectedUser !== undefined && info.username !== expectedUser)) {
        this.clear()
        return false
      }
      if (this.isLoggedIn && this.username !== info.username) this.clear()
      this.username = info.username
      this.displayName = info.displayName
      this.role = info.role
      return true
    },
    async logout() {
      const generation = this.generation
      try {
        await authApi.logout()
      } finally {
        if (generation === this.generation) this.clear()
      }
    },
    clear() {
      this.generation++
      this.signingIn = false
      this.username = ''
      this.displayName = ''
      this.role = ''
      this.csrf = ''
    },
  },
})
