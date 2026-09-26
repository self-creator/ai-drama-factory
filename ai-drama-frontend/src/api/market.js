import http from '@/utils/http'

export const marketApi = {
  /** 数据源与采集任务状态 */
  sources: () => http.get('/market/sources'),
  /** 热榜：?platform=&genre=&limit= */
  rankings: (params) => http.get('/market/rankings', { params }),
  /** 题材聚合 */
  genres: () => http.get('/market/genres'),
  /** 触发采集（真实执行，返回条数/来源/失败明细；取不到数据会报错而不是假装成功） */
  collect: (body) => http.post('/market/collect', body || {}),

  /** 市场雷达：新鲜度 / 新上榜 / 掉榜 / 升降 / 题材分布 */
  radar: () => http.get('/market/radar'),
  /** 趋势：?platform=&days= */
  trend: (params) => http.get('/market/trend', { params }),
  /** 市场偏好摘要（剧本生成前"该拍什么"） */
  preference: () => http.get('/market/preference'),

  /** 自有发行观察（正反馈层） */
  ownList: () => http.get('/market/own'),
  ownCreate: (body) => http.post('/market/own', body),
  // 注意：后端 **没有** GET /market/own/{id}（MarketController 只提供
  // GET 列表 / POST 新建 / GET roi / DELETE {id}）。
  // 原来这里声明过一个 ownDetail，但全线无人调用 —— 属于"幽灵接口"：
  // 一旦有人顺手用上，就会撞 405/500。已删除，需要详情请直接用列表里的数据。
  ownRoi: () => http.get('/market/own/roi'),
  ownRemove: (id) => http.delete(`/market/own/${id}`),
}

export const analyticsApi = {
  /** 剧目指标总览 */
  overview: (id) => http.get(`/analytics/projects/${id}/overview`),
  /** 趋势（后端参数名为 days，默认 30） */
  trend: (id, days) => http.get(`/analytics/projects/${id}/trend`, { params: { days } }),
  /** 逐场流失点（可选按集过滤） */
  dropoff: (id, episodeNo) =>
    http.get(`/analytics/projects/${id}/dropoff`, { params: { episodeNo } }),
  /** 平台拆分 */
  platforms: (id) => http.get(`/analytics/projects/${id}/platforms`),
  /** 全局概览 */
  global: () => http.get('/analytics/global'),
}
