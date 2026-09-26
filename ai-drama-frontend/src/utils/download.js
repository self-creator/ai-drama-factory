import { ElMessage, ElLoading } from 'element-plus'
import { getToken } from '@/utils/http'

/**
 * 带鉴权的文件下载。
 *
 * 下载接口都挂在 `/api` 下且要 JWT，所以不能直接 `<a href>`（会 401），
 * 必须先自己发一次带 `Authorization` 的请求，把响应体转成 blob，再交给 `<a download>`。
 *
 * 三个调用点（资产 / 成片 / 整包）共用这里，免得各写一遍、各踩一遍：
 *
 * 1. **blob URL 不能立刻 revoke**。`createObjectURL` 建出来的 URL 必须活到浏览器
 *    真正把数据读完；紧跟着 `revokeObjectURL` 会让大文件（成片动辄几十 MB）
 *    静默失败——点了没反应，控制台也不报错，最难查。
 * 2. **`<a>` 要挂进 document 再 click**。游离节点在 Firefox 下不触发下载，
 *    Chrome 只是"恰好能行"，不该依赖这种巧合。
 * 3. **把后端的失败原因带出来**。错误体是 `{error, message, hint}`，
 *    只显示 `HTTP 400` 等于把最有用的一句话丢掉——路径失效时后端明说
 *    "文件不存在或已被清理（若曾重跑该阶段…）"，用户才知道下一步该做什么。
 *
 * @param {string} url          形如 `/api/dramas/{id}/assets/{aid}/download`
 * @param {string} fallbackName 后端没给 Content-Disposition 时用的文件名
 * @returns {Promise<boolean>}  是否成功触发下载
 */
export async function downloadWithAuth(url, fallbackName = 'download.bin') {
  const name = safeFileName(fallbackName)
  const loading = delayedLoading(name)

  let resp
  try {
    resp = await fetch(url, { headers: { Authorization: `Bearer ${getToken()}` } })
  } catch (e) {
    loading.close()
    ElMessage.error(`下载失败：${e?.message || '网络异常，后端可能已断开'}`)
    return false
  }

  if (!resp.ok) {
    loading.close()
    ElMessage.error(await failureText(resp))
    return false
  }

  let blob
  try {
    blob = await resp.blob()
  } catch (e) {
    loading.close()
    ElMessage.error(`读取响应失败：${e?.message || e}`)
    return false
  }
  loading.close()

  // 空文件多半不是"下载成功"，而是产物没生成/已被取代清理。
  // 直接存一个 0 字节文件会让人以为功能是好的。
  if (!blob.size) {
    ElMessage.error('下载内容为空（0 字节）：该产物可能尚未生成，或已被新产物取代')
    return false
  }

  saveBlob(blob, headerFilename(resp) || name)
  return true
}

/** 文件名里的路径分隔符与控制字符会让浏览器改写或拒绝，先统一成下划线。 */
export function safeFileName(name) {
  const cleaned = String(name ?? '')
    // eslint-disable-next-line no-control-regex
    .replace(/[\\/:*?"<>|\u0000-\u001f]/g, '_')
    .trim()
  return cleaned || 'download.bin'
}

/**
 * 成片可能几十 MB，整个响应体下完才会弹保存框，中间没反馈容易让人以为卡死。
 * 但小文件一瞬间就好，立刻弹 loading 反而闪一下——所以延迟 400ms 再显示。
 */
function delayedLoading(name) {
  let inst = null
  const timer = setTimeout(() => {
    inst = ElLoading.service({ text: `正在下载 ${name} …`, background: 'rgba(0, 0, 0, 0.35)' })
  }, 400)
  return {
    close() {
      clearTimeout(timer)
      if (inst) inst.close()
    },
  }
}

/** 错误体优先 message（中文可读），其次 hint（怎么修），都没有才退回状态码。 */
async function failureText(resp) {
  try {
    const body = await resp.json()
    const parts = [body.message || body.error].filter(Boolean)
    if (body.hint) parts.push(`（${body.hint}）`)
    if (parts.length) return `下载失败：${parts.join('')}`
  } catch {
    /* 非 JSON（网关错误页等），走下面的兜底 */
  }
  return `下载失败（HTTP ${resp.status}）`
}

/** 后端 Content-Disposition 给的文件名比前端猜的准，优先用。 */
function headerFilename(resp) {
  const cd = resp.headers.get('Content-Disposition') || ''
  const star = /filename\*=UTF-8''([^;]+)/i.exec(cd)
  if (star) {
    try {
      return decodeURIComponent(star[1])
    } catch {
      /* 非法转义就退回普通 filename */
    }
  }
  const plain = /filename="?([^";]+)"?/i.exec(cd)
  return plain ? plain[1] : ''
}

function saveBlob(blob, filename) {
  const href = URL.createObjectURL(blob)
  const a = document.createElement('a')
  a.href = href
  a.download = filename
  a.style.display = 'none'
  document.body.appendChild(a) // Firefox 对游离节点不触发下载
  a.click()
  a.remove()
  // 不能立刻 revoke：浏览器异步去取这份 blob，立刻释放会让大文件下载失败。
  // 60s 足够任何下载起步，也不会把内存一直占着。
  setTimeout(() => URL.revokeObjectURL(href), 60_000)
}
