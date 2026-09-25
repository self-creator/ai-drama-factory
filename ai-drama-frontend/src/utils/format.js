/** 通用格式化工具。 */

/** 字节数 → 人类可读。真实产物看体积（真视频 ~2.9MB / 真配音 ~40KB / mock 180B）。 */
export function formatBytes(n) {
  if (n == null || isNaN(n)) return '—'
  if (n < 1024) return `${n} B`
  if (n < 1024 * 1024) return `${(n / 1024).toFixed(1)} KB`
  return `${(n / 1024 / 1024).toFixed(2)} MB`
}

/**
 * 毫秒 → mm:ss / h:mm:ss。
 * 时长一律以**实测值**为准（README §1.3：字幕时间轴必须按实测累加，不能按字数估算）。
 */
export function formatDuration(ms) {
  if (ms == null || isNaN(ms)) return '—'
  const total = Math.round(ms / 1000)
  const h = Math.floor(total / 3600)
  const m = Math.floor((total % 3600) / 60)
  const s = total % 60
  const pad = (x) => String(x).padStart(2, '0')
  return h > 0 ? `${h}:${pad(m)}:${pad(s)}` : `${pad(m)}:${pad(s)}`
}

/** 时间戳 → YYYY-MM-DD HH:mm:ss。 */
export function formatTime(v) {
  if (!v) return '—'
  const d = new Date(v)
  if (isNaN(d.getTime())) return String(v)
  const pad = (x) => String(x).padStart(2, '0')
  return (
    `${d.getFullYear()}-${pad(d.getMonth() + 1)}-${pad(d.getDate())} ` +
    `${pad(d.getHours())}:${pad(d.getMinutes())}:${pad(d.getSeconds())}`
  )
}

export function formatDate(v) {
  if (!v) return '—'
  const d = new Date(v)
  if (isNaN(d.getTime())) return String(v)
  const pad = (x) => String(x).padStart(2, '0')
  return `${d.getFullYear()}-${pad(d.getMonth() + 1)}-${pad(d.getDate())}`
}

/** 分 → 元。 */
export function centsToYuan(cents) {
  if (cents == null || isNaN(cents)) return '—'
  return (cents / 100).toFixed(2)
}

/**
 * 已等待时长的人性化展示（README §3.4：排队时间**必须**展示给用户）。
 * 返回 "X 分 Y 秒" / "Y 秒"。
 */
export function formatWaiting(ms) {
  if (ms == null || isNaN(ms) || ms < 0) return '—'
  const total = Math.floor(ms / 1000)
  const m = Math.floor(total / 60)
  const s = total % 60
  return m > 0 ? `${m} 分 ${s} 秒` : `${s} 秒`
}

/** 相对时间（列表里用）。 */
export function relativeTime(v) {
  if (!v) return '—'
  const d = new Date(v)
  if (isNaN(d.getTime())) return String(v)
  const diff = Date.now() - d.getTime()
  if (diff < 60_000) return '刚刚'
  if (diff < 3_600_000) return `${Math.floor(diff / 60_000)} 分钟前`
  if (diff < 86_400_000) return `${Math.floor(diff / 3_600_000)} 小时前`
  if (diff < 7 * 86_400_000) return `${Math.floor(diff / 86_400_000)} 天前`
  return formatDate(v)
}

/** 安全解析后端可能返回的 JSON 字符串字段（如 scriptJson）。 */
export function parseJsonSafely(v) {
  if (v == null) return null
  if (typeof v === 'object') return v
  try {
    return JSON.parse(v)
  } catch {
    return null
  }
}
