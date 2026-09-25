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
}

/** 导出：直接给浏览器下载 URL（带 token 走 blob 更稳，这里由组件用 download 处理）。 */
export const exportApi = {
  filmUrl: (id, eid) => `/api/dramas/${id}/export/film/${eid}`,
  packageUrl: (id) => `/api/dramas/${id}/export/package`,
  assetUrl: (id, aid) => `/api/dramas/${id}/assets/${aid}/download`,
}
