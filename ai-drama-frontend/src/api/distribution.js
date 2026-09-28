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
  // ★ 目标值必须走 **body**：后端从 @RequestBody 读（与 bind/update 同一约定）。
  //   走 `params:` 会被 Spring 静默丢弃 ⇒ authorize 恒为 true、toggle 变成盲翻转，
  //   界面提示"已取消授权"时服务端其实刚设成 true。门禁 docs/verify-api-params.sh 守这条。
  authorize: (id, authorized) => http.post(`/accounts/${id}/authorize`, { authorized }),
  toggle: (id, enabled) => http.post(`/accounts/${id}/toggle`, { enabled }),
  unbind: (id) => http.delete(`/accounts/${id}`),
  stats: () => http.get('/accounts/stats'),
}
