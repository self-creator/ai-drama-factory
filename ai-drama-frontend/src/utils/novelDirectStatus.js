/**
 * 「小说直通」任务状态公共工具：状态中文文案 / 进行中判定 / 标签色 / 时间格式化。
 * 供生成编剧页（NovelDirectView）、历史任务页（NovelHistoryView）、资产明细页（NovelAssetsView）共用。
 */

// 后端存的是枚举名，列表里统一转中文；带 ⟳ 前缀的是「进行中」。
export const STATUS_TEXT = {
  PENDING: '排队中',
  SCREENPLAY_RUNNING: 'AI 编剧中',
  SCREENPLAY_DONE: '编剧已就绪，待确认',
  STORYBOARD_RUNNING: 'AI 分镜拆分中',
  RUNNING: 'AI 编剧与分镜拆分中',
  CHECKING: '自校验中',
  DONE: '待确认',
  CONFIRMED: '已确认',
  ASSETS_RUNNING: '素材生成中',
  ASSETS_DONE: '素材待验收',
  COMFY_BOOTING: '成片模块启动中',
  PRODUCTION_RUNNING: '成片生产中',
  PRODUCTION_DONE: '成片已完成',
  FAILED: '失败',
  PRODUCTION_FAILED: '成片失败',
}

// 进行中：删除会打断后台线程，列表要标出来、删除要二次确认
export const RUNNING_STATUS = new Set([
  'PENDING', 'SCREENPLAY_RUNNING', 'STORYBOARD_RUNNING', 'RUNNING',
  'CHECKING', 'ASSETS_RUNNING', 'COMFY_BOOTING', 'PRODUCTION_RUNNING',
])

export const isRunning = (s) => RUNNING_STATUS.has(s)

export const statusTextOf = (s) => STATUS_TEXT[s] || s || '—'

/** 后端给的是 Instant（UTC 带 T/Z），转本地时间；空值显示 — */
export const fmtTime = (v) => {
  if (!v || v === 'null') return '—'
  const d = new Date(v)
  return isNaN(d.getTime()) ? String(v).slice(0, 19) : d.toLocaleString('zh-CN', { hour12: false })
}

export const statusType = (s) =>
  isRunning(s) ? 'warning'
    : (s === 'FAILED' || s === 'PRODUCTION_FAILED') ? 'danger'
      : (s === 'CONFIRMED' || s === 'PRODUCTION_DONE') ? 'success'
        : 'info'
