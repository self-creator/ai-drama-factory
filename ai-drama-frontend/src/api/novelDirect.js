import http from '@/utils/http'

/** 小说直通：粘贴章节 → 编剧/分镜 → 自校验清单 → 确认落盘。 */
export const novelDirectApi = {
  create: (body) => http.post('/novel-direct', body),
  /** 外部导入：分镜 JSON + 角色图/镜关键帧图（FormData），跳过 LLM，走自校验→检视→素材→出片。 */
  importProject: (formData) => http.post('/novel-direct/import', formData, { timeout: 120000 }),
  generateNovel: (theme, model, mode = 'full', provider = 'local', reviewMode = 'unrestricted') =>
    http.post('/novel-direct/generate-novel', { theme, model, mode, provider, reviewMode }, { timeout: 5400000 }),
  screenplayConfirm: (id) => http.post(`/novel-direct/${id}/screenplay-confirm`),
  detail: (id) => http.get(`/novel-direct/${id}`),
  list: (page = 1, size = 20) => http.get('/novel-direct', { params: { page, size } }),
  /** 删除历史任务（force=true 才允许删「进行中」的）。只删记录，不动落盘目录。 */
  remove: (id, force = false) => http.delete(`/novel-direct/${id}`, { params: { force } }),
  confirm: (id) => http.post(`/novel-direct/${id}/confirm`),
  /** 从指定节点重新执行（回退该节点及下游）。stage ∈ screenplay|storyboard|assets|produce。 */
  rerun: (id, stage) => http.post(`/novel-direct/${id}/rerun`, null, { params: { stage } }),
  /** 出片验收失败后：调 accept_loop 出两档分类（B 重出 / C 豁免）。 */
  acceptClassify: (id) => http.post(`/novel-direct/${id}/accept-classify`),
  /** 单镜重出：只重出勾选的失败镜（gen.only 补丁）。 */
  regenShots: (id, shots) => http.post(`/novel-direct/${id}/regen-shots`, { shots }),
  /** 豁免留痕：人判豁免写进 _flips.jsonl。 */
  waiveShot: (id, shot, reason) => http.post(`/novel-direct/${id}/waive-shot`, { shot, reason }),
  /** 自学习看板：门槛指标 + 升级候选 + 两周0误伤升硬门禁提示。 */
  selfLearning: () => http.get('/novel-direct/self-learning'),
  generateAssets: (id) => http.post(`/novel-direct/${id}/generate-assets`),
  produce: (id) => http.post(`/novel-direct/${id}/produce`),
  /** 取消出片：kill 当前 run 进程树，回退到素材已确认。 */
  cancelProduction: (id) => http.post(`/novel-direct/${id}/cancel-production`),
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
