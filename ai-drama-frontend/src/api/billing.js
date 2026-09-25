import http from '@/utils/http'

export const billingApi = {
  /** 套餐列表（?forTeam= 可选） */
  plans: (params) => http.get('/plans', { params }),
  /** 我的订阅 */
  subscriptions: () => http.get('/subscriptions'),
  /**
   * 订阅。**赠送积分每套餐只发一次**：返回的 creditsGranted 为 0 表示
   * 该套餐首赠已领过，本次只切换订阅、不重复发放（grantNote 里有说明）。
   */
  subscribe: (planCode) => http.post('/subscriptions', { planCode }),
  /** 各套餐首赠领取状态（claimed / claimedAt / grantedAmount），用于提示「已领过赠送」 */
  planGrants: () => http.get('/subscriptions/plan-grants'),
  cancelSubscription: (id) => http.post(`/subscriptions/${id}/cancel`, {}),

  /** 余额 + 对账（balance/totalIn/totalOut/expected/balanced） */
  credits: () => http.get('/credits'),
  /** 积分流水（limit / direction: IN|OUT） */
  transactions: (params) => http.get('/credits/transactions', { params }),
  /** 阶段消费明细（按能力/工序聚合），days 默认 30 */
  usage: (days) => http.get('/credits/usage', { params: { days } }),
  /** 充值下单（后端字段为 credits，amountCents 可选） */
  topup: (credits, channel) => http.post('/credits/topup', { credits, channel }),
  topupOrders: () => http.get('/credits/orders'),

  /** 平台收入报表（ADMIN） */
  revenue: (days) => http.get('/revenue', { params: { days } }),
  /** 供应商费率表（ADMIN） */
  rates: (providerId) => http.get('/revenue/rates', { params: { providerId } }),
  /** 插件生态分成结算（ADMIN）：{ providerId, period: 'yyyy-MM' } */
  settle: (body) => http.post('/earnings/settle', body),
  /** 结算单列表（ADMIN） */
  earnings: (params) => http.get('/earnings', { params }),
}
