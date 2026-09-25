import axios from 'axios'
import { ElMessage } from 'element-plus'
import router from '@/router'

/**
 * 统一 HTTP 客户端。
 *
 * 约定（与后端 GlobalExceptionHandler 对齐）：
 *   错误响应体：{ error, message, hint, status }
 *   401 → 清 token 跳登录；其它 → 弹 message（后端已给中文可读文案）
 *
 * JWT 走 Authorization: Bearer —— 与后端 AuthFilter 一致。
 */
const http = axios.create({
  baseURL: '/api',
  timeout: 60_000,
})

const TOKEN_KEY = 'drama_token'

export function getToken() {
  return localStorage.getItem(TOKEN_KEY) || ''
}
export function setToken(t) {
  if (t) localStorage.setItem(TOKEN_KEY, t)
}
export function clearToken() {
  localStorage.removeItem(TOKEN_KEY)
}

// ---------------- 请求拦截 ----------------
http.interceptors.request.use((config) => {
  const token = getToken()
  if (token) {
    config.headers.Authorization = `Bearer ${token}`
  }
  return config
})

// ---------------- 响应拦截 ----------------
http.interceptors.response.use(
  (resp) => resp.data,
  (error) => {
    const { response, config } = error
    const silent = config && config.silent === true

    if (!response) {
      if (!silent) ElMessage.error('网络异常：后端未启动或已断开')
      return Promise.reject(error)
    }

    const { status, data } = response
    const msg = (data && (data.message || data.error)) || `请求失败（HTTP ${status}）`

    if (status === 401) {
      clearToken()
      // 未登录访问时本就不该弹错（例如路由守卫探测）
      if (!silent) ElMessage.warning('登录已过期，请重新登录')
      const current = router.currentRoute.value
      if (current.name !== 'login') {
        router.replace({ name: 'login', query: { redirect: current.fullPath } })
      }
    } else if (status === 403) {
      if (!silent) ElMessage.error(msg || '没有权限执行该操作')
    } else if (!silent) {
      ElMessage.error(msg)
    }

    return Promise.reject(error)
  },
)

export default http
