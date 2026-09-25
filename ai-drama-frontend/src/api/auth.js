import http from '@/utils/http'

export const authApi = {
  /** 注册（默认 EDITOR，赠 100 积分）。返回 {token, tokenType, user} */
  register: (body) => http.post('/auth/register', body),
  /** 登录，body = {username, password}。返回 {token, tokenType, user} */
  login: (body) => http.post('/auth/login', body),
  /** 当前用户。未登录后端返回 401（一键启动脚本即靠它探活） */
  me: () => http.get('/auth/me', { silent: true }),
  /** 已登录资料 */
  profile: () => http.get('/auth/profile'),
}
