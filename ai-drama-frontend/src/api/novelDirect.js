import http from '@/utils/http'

/** 小说直通：粘贴章节 → 编剧/分镜 → 自校验清单 → 确认落盘。 */
export const novelDirectApi = {
  create: (body) => http.post('/novel-direct', body),
  detail: (id) => http.get(`/novel-direct/${id}`),
  list: () => http.get('/novel-direct'),
  confirm: (id) => http.post(`/novel-direct/${id}/confirm`),
  generateAssets: (id) => http.post(`/novel-direct/${id}/generate-assets`),
  produce: (id) => http.post(`/novel-direct/${id}/produce`),
}
