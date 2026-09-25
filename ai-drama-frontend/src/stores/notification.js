import { defineStore } from 'pinia'
import { notificationApi } from '@/api/workspace'

/** 站内通知：只在登录后轮询未读数。 */
export const useNotificationStore = defineStore('notification', {
  state: () => ({
    unread: 0,
    items: [],
    loading: false,
    _timer: null,
  }),

  actions: {
    async fetchUnread() {
      try {
        const d = await notificationApi.unreadCount()
        this.unread = d?.unread ?? 0
      } catch {
        // 未登录/网络问题不动静默忽略
      }
    },

    async fetchList() {
      this.loading = true
      try {
        const d = await notificationApi.list()
        this.items = d?.items || []
        this.unread = d?.unread ?? 0
      } finally {
        this.loading = false
      }
    },

    async markRead(id) {
      const d = await notificationApi.markRead(id)
      const it = this.items.find((x) => x.id === id)
      if (it) it.read = true
      this.unread = d?.unread ?? Math.max(0, this.unread - 1)
    },

    async markAllRead() {
      await notificationApi.markAllRead()
      this.items.forEach((x) => (x.read = true))
      this.unread = 0
    },

    async clear() {
      await notificationApi.clear()
      this.items = []
      this.unread = 0
    },

    /** 每 60 秒轮询未读数；登录后启动、登出停止。 */
    startPolling() {
      this.stopPolling()
      this.fetchUnread()
      this._timer = setInterval(() => this.fetchUnread(), 60_000)
    },

    stopPolling() {
      if (this._timer) {
        clearInterval(this._timer)
        this._timer = null
      }
    },
  },
})
