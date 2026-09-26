import http from '@/utils/http'

export const modelApi = {
  /** 策略清单 [{name, displayName, rule}] */
  strategies: () => http.get('/models/strategies'),
  /** 全量价格目录（按能力分组，含 cheapest/fastest） */
  catalog: () => http.get('/models/catalog'),
  /** 生成方案（不落地）：?strategy=COST_FIRST&capability=... */
  plan: (params) => http.get('/models/plan', { params }),
  /** 当前生效选型与路由 */
  current: () => http.get('/models/current'),
  /** ★ 仍在用 mock 的能力清单 —— "为什么还有 mock 数据"的权威答案 */
  coverage: () => http.get('/models/coverage'),
  /** ADMIN：应用选型 */
  apply: (strategy, capability) =>
    http.post('/models/apply', {}, { params: { strategy, ...(capability ? { capability } : {}) } }),
  /** ADMIN：重置回启动态（不是清空路由） */
  reset: () => http.post('/models/reset', {}),
  /** ADMIN：单能力连通性自检（真打一次最小请求） */
  probe: (providerId, capability) =>
    http.post('/models/probe', {}, { params: { providerId, capability } }),
  /** ADMIN：手动指定单个能力走哪个 provider（立即生效，不落盘） */
  override: (capability, providerId) =>
    http.post('/models/override', {}, { params: { capability, providerId } }),
  /** ADMIN：撤销单个能力的手动覆盖，退回启动态基线 */
  revokeOverride: (capability) =>
    http.delete('/models/override', { params: { capability } }),
  /** 单能力选型 */
  select: (params) => http.get('/models/select', { params }),
}
