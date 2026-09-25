import http from '@/utils/http'

export const adminApi = {
  /** 总览 */
  overview: () => http.get('/admin/overview'),
  /** 健康检查（含 registry/registered/mockCapabilities/overrides/plugins） */
  health: () => http.get('/admin/health'),

  /** 用户 CRUD */
  users: (params) => http.get('/admin/users', { params }),
  createUser: (body) => http.post('/admin/users', body),
  /** 后端用 PUT 修改用户 */
  updateUser: (id, body) => http.put(`/admin/users/${id}`, body),
  resetPassword: (id, password) => http.post(`/admin/users/${id}/password`, { password }),
  /** 后端取字段名 credits（不是 amount） */
  grantCredits: (id, credits, memo) => http.post(`/admin/users/${id}/credits`, { credits, memo }),
  removeUser: (id) => http.delete(`/admin/users/${id}`),

  /** 套餐：后端是 POST + code 幂等 upsert，没有独立 update 端点 */
  plans: () => http.get('/admin/plans'),
  upsertPlan: (body) => http.post('/admin/plans', body),
  removePlan: (id) => http.delete(`/admin/plans/${id}`),

  /** 供应商费率 */
  rates: () => http.get('/admin/rates'),
  upsertRate: (body) => http.post('/admin/rates', body),
  removeRate: (id) => http.delete(`/admin/rates/${id}`),

  /** 团队 */
  teams: () => http.get('/admin/teams'),
  /** 后端是翻转语义，不带参数 */
  toggleTeam: (id) => http.post(`/admin/teams/${id}/toggle`, {}),
}

export const pluginApi = {
  /** 重新扫描并装载插件目录 */
  reload: () => http.post('/plugins/reload', {}),
}
