import http from '@/utils/http'

export const distributionApi = {
  /** 平台列表（已按 platformId 归并，含 ready / providers） */
  platforms: () => http.get('/distributions/platforms'),
  /** 排期单列表 */
  list: () => http.get('/distributions'),
  detail: (id) => http.get(`/distributions/${id}`),
  /** 某剧目的分发记录 */
  byDrama: (id) => http.get(`/dramas/${id}/distributions`),
  /** 建排期单（同集同平台非终态拒绝 → 幂等） */
  create: (body) => http.post('/distributions', body),
  /** 立即发布 */
  publish: (id) => http.post(`/distributions/${id}/publish`, {}),
  /** 取消 */
  cancel: (id) => http.post(`/distributions/${id}/cancel`, {}),
  remove: (id) => http.delete(`/distributions/${id}`),
  stats: () => http.get('/distributions/stats'),
}

export const accountApi = {
  list: () => http.get('/accounts'),
  /** 绑定账号（不存明文凭证） */
  bind: (body) => http.post('/accounts', body),
  authorize: (id, authorized) =>
    http.post(`/accounts/${id}/authorize`, {}, { params: { authorized } }),
  toggle: (id, enabled) => http.post(`/accounts/${id}/toggle`, {}, { params: { enabled } }),
  unbind: (id) => http.delete(`/accounts/${id}`),
  stats: () => http.get('/accounts/stats'),
}
