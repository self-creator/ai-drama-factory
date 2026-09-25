import http from '@/utils/http'

export const workspaceApi = {
  /** 工作台总览：{user, stats, quota} */
  overview: () => http.get('/workspace/overview'),
  /** 我的项目 */
  projects: () => http.get('/workspace/projects'),
  /** 动态流（积分流水 + 分发记录合并，按时间倒序） */
  activity: () => http.get('/workspace/activity'),
  /** 修改资料/预算阈值 */
  updateSettings: (body) => http.put('/workspace/settings', body),
}

export const teamApi = {
  /** 我的团队（可能为 null） */
  mine: () => http.get('/teams/mine'),
  /** 建团 */
  create: (body) => http.post('/teams', body),
  /** 成员 */
  members: (id) => http.get(`/teams/${id}/members`),
  /** 用邀请码加入 */
  join: (inviteCode) => http.post('/teams/join', { inviteCode }),
}

export const notificationApi = {
  /** 列表 */
  list: () => http.get('/notifications'),
  /** 未读数 */
  unreadCount: () => http.get('/notifications/unread-count', { silent: true }),
  markRead: (id) => http.post(`/notifications/${id}/read`, {}),
  markAllRead: () => http.post('/notifications/read-all', {}),
  clear: () => http.delete('/notifications'),
}
