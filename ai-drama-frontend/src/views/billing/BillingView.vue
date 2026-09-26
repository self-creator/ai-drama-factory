<template>
  <div class="page" v-loading="loading">
    <PageHeader title="订阅与计费" subtitle="套餐 · 订阅 · 积分账本 · 充值 —— 余额 = Σ(入账) − Σ(出账)，每次变动都留流水">
      <template #actions>
        <el-button :icon="Refresh" @click="loadAll">刷新</el-button>
        <el-button type="primary" :icon="Wallet" @click="topupDialog = true">充值积分</el-button>
      </template>
    </PageHeader>

    <!-- 账户对账总览 -->
    <el-row :gutter="12" class="stat-row">
      <el-col :span="6">
        <el-card shadow="never" class="stat-card">
          <div class="stat-label">当前余额</div>
          <div class="stat-value primary">{{ fmtNum(credits?.balance) }}</div>
        </el-card>
      </el-col>
      <el-col :span="6">
        <el-card shadow="never" class="stat-card">
          <div class="stat-label">累计入账</div>
          <div class="stat-value in">+{{ fmtNum(credits?.totalIn) }}</div>
        </el-card>
      </el-col>
      <el-col :span="6">
        <el-card shadow="never" class="stat-card">
          <div class="stat-label">累计出账</div>
          <div class="stat-value out">-{{ fmtNum(credits?.totalOut) }}</div>
        </el-card>
      </el-col>
      <el-col :span="6">
        <el-card shadow="never" class="stat-card">
          <div class="stat-label">对账状态</div>
          <div class="stat-value">
            <el-tag :type="credits?.balanced ? 'success' : 'danger'" size="large">
              {{ credits?.balanced ? '平衡' : '不平' }}
            </el-tag>
          </div>
        </el-card>
      </el-col>
    </el-row>

    <el-alert
      v-if="credits && !credits.balanced"
      type="error"
      :closable="false"
      show-icon
      style="margin-bottom: 16px"
      :title="credits.warning || '对账不平：余额与流水累计不一致'"
    />

    <el-tabs v-model="tab">
      <!-- 套餐 -->
      <el-tab-pane label="套餐与订阅" name="plans">
        <el-alert
          type="info"
          :closable="false"
          show-icon
          class="rule-alert"
          title="套餐赠送积分每个套餐只发放一次"
          description="取消订阅或来回切换套餐都不会重复到账。想再要积分请用「充值积分」。"
        />

        <div class="picker-tip">
          <el-icon><Pointer /></el-icon>
          <span>点下方任意套餐卡片选择，再点底部「订阅」按钮完成切换。</span>
        </div>

        <el-row :gutter="16">
          <el-col :span="8" v-for="p in plans" :key="p.code">
            <el-card
              shadow="never"
              class="plan-card"
              :class="{ active: activePlanCode === p.code, selected: selectedPlanCode === p.code }"
              @click="selectPlan(p)"
            >
              <div class="plan-head">
                <div class="plan-name">{{ p.name }}</div>
                <span class="plan-check" :class="{ on: selectedPlanCode === p.code }">
                  <el-icon v-if="selectedPlanCode === p.code"><Check /></el-icon>
                </span>
              </div>

              <div class="plan-badges">
                <el-tag v-if="activePlanCode === p.code" size="small" type="success">当前套餐</el-tag>
                <el-tag v-if="isGrantClaimed(p)" size="small" type="warning" effect="plain">
                  赠送已领取
                </el-tag>
              </div>

              <div class="plan-price">
                {{ centsToYuan(p.priceCents) }}
                <span class="plan-cycle">/ {{ cycleLabel(p.cycle) }}</span>
              </div>
              <div class="plan-credit">
                每月赠送 {{ fmtNum(p.monthlyCredits) }} 积分
                <span v-if="isGrantClaimed(p)" class="credit-note">（该套餐已领过，不再重复发放）</span>
              </div>
              <ul class="plan-features">
                <li v-for="(f, i) in featureList(p.features)" :key="i">{{ f }}</li>
              </ul>
            </el-card>
          </el-col>
        </el-row>
        <el-empty v-if="!plans.length" description="暂无可用套餐" :image-size="80" />

        <!-- 底部操作条：先选后订 -->
        <div class="action-bar">
          <div class="action-info">
            <template v-if="selectedPlan">
              <span class="action-label">已选：</span>
              <span class="action-plan">{{ selectedPlan.name }}</span>
              <span class="action-sep">·</span>
              <span>{{ centsToYuan(selectedPlan.priceCents) }}/{{ cycleLabel(selectedPlan.cycle) }}</span>
              <span class="action-sep">·</span>
              <span v-if="willGrant" class="action-grant">
                本次到账 {{ fmtNum(selectedPlan.monthlyCredits) }} 积分
              </span>
              <span v-else class="action-nogrant">本次不赠送积分（已领取过）</span>
            </template>
            <span v-else class="action-placeholder">请先选择要订阅的套餐</span>
          </div>
          <el-button
            type="primary"
            size="large"
            :loading="submitting"
            :disabled="!canSubscribe"
            @click="doSubscribe"
          >
            {{ subscribeButtonText }}
          </el-button>
        </div>

        <el-card shadow="never" class="block">
          <template #header>
            <div class="card-head">
              <span>我的订阅</span>
              <el-tag v-if="activePlanName" type="success" effect="plain" size="small">
                当前：{{ activePlanName }}
              </el-tag>
            </div>
            <div class="sub-hint">
              订阅按用户只维护一行 —— 切换套餐是就地改写当前记录，不新增历史行，所以这张表始终只有当前这一条。
            </div>
          </template>
          <el-table :data="subscriptions" size="small" stripe>
            <el-table-column label="套餐" min-width="140">
              <template #default="{ row }">
                {{ planNameOf(row.planCode) }}
                <span class="dim">（{{ row.planCode }}）</span>
              </template>
            </el-table-column>
            <el-table-column label="状态" width="110">
              <template #default="{ row }">
                <el-tag size="small" :type="row.status === 'ACTIVE' && !row.expired ? 'success' : 'info'">
                  {{ row.status }}
                </el-tag>
                <el-tag v-if="row.expired" size="small" type="warning" style="margin-left: 4px">已过期</el-tag>
              </template>
            </el-table-column>
            <el-table-column label="开始" width="170">
              <template #default="{ row }">{{ formatTime(row.startedAt) }}</template>
            </el-table-column>
            <el-table-column label="到期" width="170">
              <template #default="{ row }">{{ formatTime(row.expiresAt) }}</template>
            </el-table-column>
            <el-table-column label="切换记录" min-width="180">
              <template #default="{ row }">
                <template v-if="row.switchCount">
                  <span>已切换 {{ row.switchCount }} 次</span>
                  <div class="dim">
                    <template v-if="row.previousPlanCode">
                      上次由「{{ planNameOf(row.previousPlanCode) }}」换入
                      <template v-if="row.lastSwitchedAt"> · {{ formatTime(row.lastSwitchedAt) }}</template>
                    </template>
                  </div>
                </template>
                <span v-else class="dim">从未切换</span>
              </template>
            </el-table-column>
            <el-table-column label="操作" width="100">
              <template #default="{ row }">
                <el-button
                  v-if="row.status === 'ACTIVE'"
                  size="small"
                  type="danger"
                  plain
                  @click="cancelSub(row)"
                >取消</el-button>
              </template>
            </el-table-column>
            <template #empty><div class="empty-note">还没有生效中的订阅</div></template>
          </el-table>
        </el-card>
      </el-tab-pane>

      <!-- 流水 -->
      <el-tab-pane label="积分流水" name="txns">
        <el-card shadow="never">
          <div class="filter-row">
            <el-radio-group v-model="direction" size="small" @change="loadTxns">
              <el-radio-button label="">全部</el-radio-button>
              <el-radio-button label="IN">入账</el-radio-button>
              <el-radio-button label="OUT">出账</el-radio-button>
            </el-radio-group>
          </div>
          <el-table :data="txns" size="small" stripe max-height="520">
            <el-table-column label="方向" width="80">
              <template #default="{ row }">
                <el-tag size="small" :type="row.direction === 'IN' ? 'success' : 'danger'">
                  {{ row.direction === 'IN' ? '入' : '出' }}
                </el-tag>
              </template>
            </el-table-column>
            <el-table-column label="变动" width="110">
              <template #default="{ row }">
                <span :class="row.direction === 'IN' ? 'text-in' : 'text-out'">
                  {{ row.direction === 'IN' ? '+' : '-' }}{{ fmtNum(Math.abs(row.amount)) }}
                </span>
              </template>
            </el-table-column>
            <el-table-column prop="reason" label="原因" width="160" />
            <el-table-column label="工序" width="110">
              <template #default="{ row }">
                <el-tag v-if="row.stage" size="small" effect="plain">{{ row.stage }}</el-tag>
                <span v-else>—</span>
              </template>
            </el-table-column>
            <el-table-column label="余额" width="100">
              <template #default="{ row }">{{ fmtNum(row.balanceAfter) }}</template>
            </el-table-column>
            <el-table-column prop="memo" label="备注" min-width="200" show-overflow-tooltip />
            <el-table-column label="时间" width="170">
              <template #default="{ row }">{{ formatTime(row.createdAt) }}</template>
            </el-table-column>
            <template #empty><div class="empty-note">暂无流水</div></template>
          </el-table>
        </el-card>
      </el-tab-pane>

      <!-- 消费明细 -->
      <el-tab-pane label="消费明细" name="usage">
        <el-card shadow="never" class="block">
          <template #header>
            <div class="card-head">
              <span>按工序聚合</span>
              <el-tag effect="plain" size="small">
                窗口 {{ days }} 天 · 共 {{ usage?.charges || 0 }} 笔 · {{ fmtNum(usage?.creditsTotal) }} 积分
              </el-tag>
            </div>
          </template>
          <el-row :gutter="16">
            <el-col :span="12">
              <div class="sub-title">按工序</div>
              <div v-for="(v, k) in usage?.byStage || {}" :key="k" class="bar-row">
                <div class="bar-label">{{ k }}</div>
                <el-progress
                  :percentage="pctOfTotal(v, usage?.creditsTotal)"
                  :stroke-width="14"
                  :show-text="false"
                />
                <div class="bar-val">{{ fmtNum(v) }}</div>
              </div>
              <el-empty v-if="!Object.keys(usage?.byStage || {}).length" description="暂无消费" :image-size="60" />
            </el-col>
            <el-col :span="12">
              <div class="sub-title">按供应商</div>
              <div v-for="(v, k) in usage?.byProvider || {}" :key="k" class="bar-row">
                <div class="bar-label">{{ k }}</div>
                <el-progress
                  :percentage="pctOfTotal(v, usage?.creditsTotal)"
                  :stroke-width="14"
                  :show-text="false"
                  color="#67c23a"
                />
                <div class="bar-val">{{ fmtNum(v) }}</div>
              </div>
              <el-empty v-if="!Object.keys(usage?.byProvider || {}).length" description="暂无消费" :image-size="60" />
            </el-col>
          </el-row>
        </el-card>
      </el-tab-pane>

      <!-- 充值订单 -->
      <el-tab-pane label="充值记录" name="orders">
        <el-card shadow="never">
          <el-table :data="orders" size="small" stripe>
            <el-table-column prop="id" label="订单号" width="200" show-overflow-tooltip />
            <el-table-column label="积分" width="110">
              <template #default="{ row }">{{ fmtNum(row.credits) }}</template>
            </el-table-column>
            <el-table-column label="金额" width="110">
              <template #default="{ row }">{{ centsToYuan(row.amountCents) }}</template>
            </el-table-column>
            <el-table-column prop="status" label="状态" width="100" />
            <el-table-column prop="channel" label="渠道" width="100" />
            <el-table-column prop="externalTxnId" label="外部单号" min-width="180" show-overflow-tooltip />
            <el-table-column label="支付时间" width="170">
              <template #default="{ row }">{{ formatTime(row.paidAt) }}</template>
            </el-table-column>
            <template #empty><div class="empty-note">暂无充值记录</div></template>
          </el-table>
        </el-card>
      </el-tab-pane>
    </el-tabs>

    <!-- 充值弹窗 -->
    <el-dialog v-model="topupDialog" title="充值积分" width="420px">
      <el-alert
        type="info"
        :closable="false"
        show-icon
        title="演示环境"
        description="当前为模拟充值：提交后订单直接标记为已支付并即时到账。"
        style="margin-bottom: 16px"
      />
      <el-form label-width="90px">
        <el-form-item label="充值积分">
          <el-input-number v-model="topupForm.credits" :min="1" :step="1000" style="width: 100%" />
        </el-form-item>
        <el-form-item label="快捷选择">
          <el-button-group>
            <el-button v-for="q in [1000, 5000, 10000, 50000]" :key="q" size="small" @click="topupForm.credits = q">
              {{ q }}
            </el-button>
          </el-button-group>
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="topupDialog = false">取消</el-button>
        <el-button type="primary" :loading="submitting" @click="doTopup">确认充值</el-button>
      </template>
    </el-dialog>
  </div>
</template>

<script setup>
import { ref, reactive, computed, onMounted } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { Refresh, Wallet, Pointer, Check } from '@element-plus/icons-vue'
import { billingApi } from '@/api/billing'
import { useUserStore } from '@/stores/user'
import PageHeader from '@/components/PageHeader.vue'
import { centsToYuan, formatTime } from '@/utils/format'

const userStore = useUserStore()
const loading = ref(false)
const tab = ref('plans')
const plans = ref([])
const subscriptions = ref([])
const credits = ref(null)
const txns = ref([])
const direction = ref('')
const usage = ref(null)
const orders = ref([])
const days = ref(30)
const topupDialog = ref(false)
const submitting = ref(false)
const topupForm = reactive({ credits: 5000 })

/** 用户在卡片上点选的套餐（还没有真正下单） */
const selectedPlanCode = ref('')
/** planCode -> { claimed, claimedAt, grantedAmount }，来自 /subscriptions/plan-grants */
const grants = ref({})

const activePlanCode = computed(() => {
  const active = subscriptions.value.find((s) => s.status === 'ACTIVE' && !s.expired)
  return active?.planCode || ''
})
const selectedPlan = computed(() => plans.value.find((p) => p.code === selectedPlanCode.value) || null)
const activePlanName = computed(() => planNameOf(activePlanCode.value))
/** 本次订阅是否能拿到赠送积分（该套餐没领过才有） */
const willGrant = computed(() => !!selectedPlan.value && !isGrantClaimed(selectedPlan.value))
const isCurrentPlan = computed(
  () => !!selectedPlanCode.value && selectedPlanCode.value === activePlanCode.value
)
const canSubscribe = computed(() => !!selectedPlan.value && !isCurrentPlan.value && !submitting.value)
const subscribeButtonText = computed(() => {
  if (!selectedPlan.value) return '订阅'
  if (isCurrentPlan.value) return '已是当前套餐'
  return `订阅「${selectedPlan.value.name}」`
})

function fmtNum(v) {
  if (v == null) return '—'
  return Number(v).toLocaleString('zh-CN')
}
function pctOfTotal(v, total) {
  if (!total) return 0
  return Math.min(100, Math.round((Number(v) / Number(total)) * 100))
}
function cycleLabel(c) {
  return { MONTHLY: '月', QUARTERLY: '季', YEARLY: '年' }[c] || c || '月'
}
function planNameOf(code) {
  if (!code) return ''
  return plans.value.find((p) => p.code === code)?.name || code
}
function isGrantClaimed(plan) {
  return !!grants.value[plan?.code]?.claimed
}
function featureList(features) {
  if (!features) return []
  let parts
  try {
    const parsed = JSON.parse(features)
    parts = Array.isArray(parsed) ? parsed : String(features)
  } catch {
    parts = String(features)
  }
  if (Array.isArray(parts)) return parts.filter(Boolean)
  // 种子数据里 features 是 "A / B / C" 这种斜杠分隔的长串，按分隔符拆成多条更好读。
  // 只认「两侧带空格的斜杠 / 逗号 / 分号」，避免把 "0.6 元/次" 这类误拆。
  return parts
    .split(/\s+\/\s+|\s*[,，;；]\s*/)
    .map((s) => s.trim())
    .filter(Boolean)
}

function selectPlan(plan) {
  if (!plan) return
  selectedPlanCode.value = plan.code
}

/** 依据当前订阅与领取记录挑一个合理的默认选中项 */
function syncDefaultSelection() {
  if (selectedPlanCode.value && plans.value.some((p) => p.code === selectedPlanCode.value)) return
  if (activePlanCode.value) {
    selectedPlanCode.value = activePlanCode.value
    return
  }
  // 没有生效订阅时：优先选「还没领过赠送」的第一个，让用户一眼看到有东西可拿
  const unclaimed = plans.value.find((p) => !isGrantClaimed(p))
  selectedPlanCode.value = (unclaimed || plans.value[0])?.code || ''
}

async function loadAll() {
  loading.value = true
  try {
    const [pl, sb, cr, us, od, gr] = await Promise.all([
      billingApi.plans().catch(() => []),
      billingApi.subscriptions().catch(() => []),
      billingApi.credits().catch(() => null),
      billingApi.usage(days.value).catch(() => null),
      billingApi.topupOrders().catch(() => []),
      billingApi.planGrants().catch(() => null),
    ])
    plans.value = Array.isArray(pl) ? pl : pl?.items || []
    subscriptions.value = Array.isArray(sb) ? sb : sb?.items || []
    credits.value = cr
    usage.value = us
    orders.value = Array.isArray(od) ? od : od?.items || []
    const g = {}
    for (const it of gr?.items || []) g[it.planCode] = it
    grants.value = g
    syncDefaultSelection()
    await loadTxns()
    // 余额变动后同步顶栏
    userStore.fetchMe()
  } finally {
    loading.value = false
  }
}

async function loadTxns() {
  try {
    const res = await billingApi.transactions({ limit: 200, direction: direction.value || undefined })
    txns.value = res?.items || []
  } catch {
    txns.value = []
  }
}

async function doSubscribe() {
  const plan = selectedPlan.value
  if (!plan) {
    ElMessage.warning('请先选择要订阅的套餐')
    return
  }
  if (isCurrentPlan.value) {
    ElMessage.info(`「${plan.name}」已是当前套餐，无需重复订阅`)
    return
  }

  const lines = [
    `套餐：${plan.name}（${centsToYuan(plan.priceCents)}/${cycleLabel(plan.cycle)}）`,
    `有效期：${cycleLabel(plan.cycle)}（自今日起）`,
  ]
  if (willGrant.value) {
    lines.push(`本次到账：${fmtNum(plan.monthlyCredits)} 积分（该套餐首赠）`)
  } else {
    lines.push(`本次到账：0 积分 —— 该套餐的赠送积分此前已领取过`)
  }
  if (activePlanCode.value) {
    lines.push(`注意：当前「${activePlanName.value}」订阅将被替换（不叠加）`)
  }

  try {
    await ElMessageBox.confirm(lines.join('<br/>'), '订阅确认', {
      type: 'info',
      dangerouslyUseHTMLString: true,
      confirmButtonText: '确认订阅',
      cancelButtonText: '再想想',
    })
  } catch {
    return // 用户取消
  }

  submitting.value = true
  try {
    const res = await billingApi.subscribe(plan.code)
    if (res?.creditsGranted > 0) {
      ElMessage.success(`已订阅「${plan.name}」，到账 ${fmtNum(res.creditsGranted)} 积分`)
    } else {
      ElMessage.success({
        message: `已切换到「${plan.name}」。${res?.grantNote || '该套餐赠送积分已领取过，本次未重复发放'}`,
        duration: 5000,
      })
    }
    await loadAll()
  } finally {
    submitting.value = false
  }
}

function cancelSub(row) {
  ElMessageBox.confirm(`确定取消订阅「${planNameOf(row.planCode)}」？`, '取消订阅', { type: 'warning' })
    .then(async () => {
      await billingApi.cancelSubscription(row.id)
      ElMessage.success('已取消')
      loadAll()
    })
    .catch(() => {})
}

async function doTopup() {
  if (!topupForm.credits || topupForm.credits <= 0) {
    ElMessage.warning('请输入充值积分')
    return
  }
  submitting.value = true
  try {
    const res = await billingApi.topup(topupForm.credits, 'mock')
    ElMessage.success(`充值成功，余额 ${res?.balanceAfter ?? '—'}`)
    topupDialog.value = false
    await loadAll()
  } finally {
    submitting.value = false
  }
}

onMounted(loadAll)
</script>

<style scoped>
.stat-row {
  margin-bottom: 16px;
}
.stat-card {
  text-align: center;
}
.stat-label {
  font-size: 13px;
  color: var(--el-text-color-secondary);
  margin-bottom: 6px;
}
.stat-value {
  font-size: 22px;
  font-weight: 600;
}
.stat-value.primary {
  color: var(--el-color-primary);
}
.stat-value.in {
  color: var(--el-color-danger);
}
.stat-value.out {
  color: var(--el-color-success);
}
.text-in {
  color: var(--el-color-danger);
  font-weight: 600;
}
.text-out {
  color: var(--el-color-success);
  font-weight: 600;
}
.rule-alert {
  margin-bottom: 12px;
}
.picker-tip {
  display: flex;
  align-items: center;
  gap: 6px;
  font-size: 13px;
  color: var(--el-text-color-secondary);
  margin-bottom: 12px;
}
.block {
  margin-top: 16px;
}
.plan-card {
  margin-bottom: 16px;
  cursor: pointer;
  border: 2px solid transparent;
  transition: border-color 0.2s, box-shadow 0.2s, transform 0.15s;
  position: relative;
}
.plan-card:hover {
  border-color: var(--el-color-primary-light-5);
  transform: translateY(-2px);
}
.plan-card.selected {
  border-color: var(--el-color-primary);
  box-shadow: 0 0 0 3px var(--el-color-primary-light-9);
}
.plan-card.active {
  border-color: var(--el-color-success);
}
.plan-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
}
.plan-badges {
  display: flex;
  gap: 6px;
  min-height: 24px;
  margin-bottom: 4px;
}
.plan-name {
  font-size: 16px;
  font-weight: 600;
  margin-bottom: 8px;
}
.plan-check {
  width: 20px;
  height: 20px;
  border-radius: 50%;
  border: 2px solid var(--el-border-color);
  display: inline-flex;
  align-items: center;
  justify-content: center;
  font-size: 12px;
  color: #fff;
  flex-shrink: 0;
  transition: background-color 0.2s, border-color 0.2s;
}
.plan-check.on {
  background: var(--el-color-primary);
  border-color: var(--el-color-primary);
}
.plan-price {
  font-size: 24px;
  font-weight: 700;
  color: var(--el-color-primary);
}
.plan-cycle {
  font-size: 13px;
  font-weight: 400;
  color: var(--el-text-color-secondary);
}
.plan-credit {
  font-size: 13px;
  color: var(--el-color-warning);
  margin: 8px 0;
}
.credit-note {
  color: var(--el-text-color-secondary);
}
.plan-features {
  list-style: none;
  padding: 0;
  margin: 0;
  font-size: 13px;
  color: var(--el-text-color-regular);
  min-height: 60px;
}
.plan-features li {
  padding: 2px 0;
}
.action-bar {
  position: sticky;
  bottom: 0;
  z-index: 5;
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 16px;
  padding: 12px 16px;
  margin: 4px 0 8px;
  background: var(--el-bg-color-overlay);
  border: 1px solid var(--el-border-color-light);
  border-radius: 8px;
  box-shadow: 0 -2px 12px rgba(0, 0, 0, 0.06);
}
.action-info {
  font-size: 14px;
  color: var(--el-text-color-regular);
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 4px;
}
.action-label {
  color: var(--el-text-color-secondary);
}
.action-plan {
  font-weight: 600;
  color: var(--el-text-color-primary);
}
.action-sep {
  color: var(--el-text-color-placeholder);
}
.action-grant {
  color: var(--el-color-danger);
  font-weight: 600;
}
.action-nogrant {
  color: var(--el-text-color-secondary);
}
.action-placeholder {
  color: var(--el-text-color-placeholder);
}
.dim {
  color: var(--el-text-color-secondary);
  font-size: 12px;
}
.card-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
}
.sub-hint {
  margin-top: 6px;
  font-size: 12px;
  line-height: 1.6;
  color: var(--el-text-color-secondary);
}
.filter-row {
  margin-bottom: 12px;
}
.sub-title {
  font-size: 13px;
  font-weight: 600;
  margin-bottom: 10px;
  color: var(--el-text-color-regular);
}
.bar-row {
  display: flex;
  align-items: center;
  gap: 10px;
  margin-bottom: 8px;
}
.bar-label {
  width: 90px;
  font-size: 12px;
  color: var(--el-text-color-regular);
  flex-shrink: 0;
}
.bar-val {
  width: 70px;
  text-align: right;
  font-size: 12px;
  flex-shrink: 0;
}
.empty-note {
  padding: 16px;
  color: var(--el-text-color-secondary);
  font-size: 13px;
}
</style>
