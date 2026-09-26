import http from '@/utils/http'

export const dramaApi = {
  /** 创建剧集 { title, theme, style, episodeCount, scenesPerEpisode } */
  create: (body) => http.post('/dramas', body),
  /** 我的/全部（ADMIN）剧目列表 */
  list: () => http.get('/dramas'),
  /** 详情（含 scriptJson/charactersJson/storyboardJson） */
  detail: (id) => http.get(`/dramas/${id}`),
  /** 启动全流程生产（异步） */
  start: (id) => http.post(`/dramas/${id}/start`, {}),
  /** 从失败阶段重试（fromStage 可为 COMPOSE / TTS 等，低成本验收手段） */
  retry: (id, fromStage) =>
    http.post(`/dramas/${id}/retry`, {}, { params: fromStage ? { fromStage } : {} }),
  /** 队列状态（含排队位置） */
  queue: (id) => http.get(`/dramas/${id}/queue`),
  /** 实时进度（PROGRESS 级别，含排队位置/已等待） */
  progress: (id) => http.get(`/dramas/${id}/progress`),
  /** 分集 */
  episodes: (id) => http.get(`/dramas/${id}/episodes`),
  /** 分场（含图/视频/音频 URI） */
  scenes: (id, eid) => http.get(`/dramas/${id}/episodes/${eid}/scenes`),
  /** 全部媒体资产 */
  assets: (id) => http.get(`/dramas/${id}/assets`),
  /** 流水线执行日志 */
  logs: (id) => http.get(`/dramas/${id}/logs`),
  /** 删除项目 */
  remove: (id) => http.delete(`/dramas/${id}`),

  // ---------------------------------------------------------------- 人工干预
  /** 11 道工序各自能改什么、什么格式、为什么值得改 */
  overrideContracts: (id) => http.get(`/dramas/${id}/overrides/contracts`),
  /** 当前生效的人工覆盖清单 */
  overrides: (id) => http.get(`/dramas/${id}/overrides`),
  /** 编辑上下文：回显该工序当前生效的产物（人工优先）+ 格式说明 */
  editContext: (id, stage) => http.get(`/dramas/${id}/stages/${stage}/edit-context`),
  /** 提交文本覆盖（自己写的剧本/分镜/角色…） */
  saveOverride: (id, stage, body) => http.put(`/dramas/${id}/stages/${stage}/override`, body),
  /** 上传媒体覆盖（自己的首帧/视频/配音/配乐/字幕/成片）。Content-Type 交给 axios 自动带 boundary */
  uploadOverride: (id, stage, formData) =>
    http.post(`/dramas/${id}/stages/${stage}/override/upload`, formData),
  /** 撤销覆盖（不传集/场号则整道工序撤销） */
  revokeOverride: (id, stage, params) =>
    http.delete(`/dramas/${id}/stages/${stage}/override`, { params }),
  /** 应用人工产物并从下一道工序续跑 */
  applyOverride: (id, stage) => http.post(`/dramas/${id}/stages/${stage}/apply`, {}),
  /** 文本优化：只返回候选，不落库 */
  optimizeText: (id, stage, body) => http.post(`/dramas/${id}/stages/${stage}/optimize`, body),
}

/** 导出：直接给浏览器下载 URL（带 token 走 blob 更稳，这里由组件用 download 处理）。 */
export const exportApi = {
  filmUrl: (id, eid) => `/api/dramas/${id}/export/film/${eid}`,
  packageUrl: (id) => `/api/dramas/${id}/export/package`,
  assetUrl: (id, aid) => `/api/dramas/${id}/assets/${aid}/download`,
}
