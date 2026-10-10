import http from '@/utils/http'

/** 小说直通：粘贴章节 → 编剧/分镜 → 自校验清单 → 确认落盘。 */
export const novelDirectApi = {
  create: (body) => http.post('/novel-direct', body),
  generateNovel: (theme, model, mode = 'full', provider = 'local', reviewMode = 'unrestricted') =>
    http.post('/novel-direct/generate-novel', { theme, model, mode, provider, reviewMode }, { timeout: 5400000 }),
  screenplayConfirm: (id) => http.post(`/novel-direct/${id}/screenplay-confirm`),
  detail: (id) => http.get(`/novel-direct/${id}`),
  list: (page = 1, size = 20) => http.get('/novel-direct', { params: { page, size } }),
  /** 删除历史任务（force=true 才允许删「进行中」的）。只删记录，不动落盘目录。 */
  remove: (id, force = false) => http.delete(`/novel-direct/${id}`, { params: { force } }),
  confirm: (id) => http.post(`/novel-direct/${id}/confirm`),
  generateAssets: (id) => http.post(`/novel-direct/${id}/generate-assets`),
  produce: (id) => http.post(`/novel-direct/${id}/produce`),
  upload: (id, target, file) => {
    const fd = new FormData()
    fd.append('file', file)
    fd.append('target', target)
    return http.post(`/novel-direct/${id}/upload`, fd)
  },
  regenerateAsset: (id, target, prompt, options = {}) =>
    http.post(`/novel-direct/${id}/regenerate-asset`, { target, prompt }, { timeout: 600000, ...options }),

  // ── 产出资产明细（过程数据透明）：扫描项目目录全部产出，按环节分组 ──
  artifacts: (id) => http.get(`/novel-direct/${id}/artifacts`),
  scanArtifacts: (id) => http.post(`/novel-direct/${id}/artifacts/scan`, {}, { timeout: 120000 }),

  // ── 小说库（AI 生成的小说自动入库；查看/删除/复用/续写）──
  listLibrary: (page = 1, size = 20) => http.get('/novel-library', { params: { page, size } }),
  libraryDetail: (id) => http.get(`/novel-library/${id}`),
  deleteLibrary: (id) => http.delete(`/novel-library/${id}`),
  continueChapter: (id, model = '', provider = 'local', reviewMode = 'unrestricted') =>
    http.post(`/novel-library/${id}/continue-chapter`, { model, provider, reviewMode }, { timeout: 5400000 }),
}
