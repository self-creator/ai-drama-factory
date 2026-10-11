<template>
  <div class="page" v-loading="loading">
    <PageHeader title="我的工作台" :subtitle="`${userStore.displayName} · ${ROLES[userStore.role] || ''}`">
      <template #actions>
        <el-button :icon="Refresh" @click="load">刷新</el-button>
        <el-button type="primary" :icon="Plus" @click="$router.push('/novel-direct')">去创作</el-button>
      </template>
    </PageHeader>

    <!-- 统计卡片：小说直通任务口径 -->
    <el-row :gutter="16" class="card-gap">
      <el-col v-for="s in statCards" :key="s.label" :span="6">
        <el-card shadow="never" class="stat-card">
          <el-icon class="stat-icon" :style="{ color: s.color }"><component :is="s.icon" /></el-icon>
          <div>
            <div class="stat-label">{{ s.label }}</div>
            <div class="stat-value">{{ s.value }}</div>
          </div>
        </el-card>
      </el-col>
    </el-row>

    <!-- 生产链路：调研 → 创作 → 反馈 -->
    <el-card shadow="never" class="card-gap chain-card">
      <template #header>
        <div class="card-header">
          <span>生产链路</span>
          <el-link type="primary" :underline="false" @click="$router.push('/market')">
            查看市场看盘
          </el-link>
        </div>
      </template>
      <div class="chain-grid">
        <div
          v-for="s in chainStages"
          :key="s.key"
          class="chain-item"
          role="link"
          tabindex="0"
          @click="$router.push(s.to)"
          @keyup.enter="$router.push(s.to)"
        >
          <div class="chain-step">{{ s.step }} {{ s.name }}</div>
          <div class="chain-value">{{ s.value }}</div>
          <div class="chain-detail">{{ s.detail }}</div>
        </div>
      </div>
      <!-- 闭环就靠这一行：没有它，上面三格只是三个并排的链接 -->
      <div v-if="chainAdvice" class="chain-advice">
        <el-icon><MagicStick /></el-icon>
        <span>{{ chainAdvice }}</span>
      </div>
    </el-card>

    <!-- 我的编剧任务：页面主体，置顶突出 -->
    <el-card shadow="never" class="card-gap feature-card">
      <template #header>
        <div class="feature-header">
          <span class="feature-title">我的编剧任务</span>
          <el-link type="primary" :underline="false" class="feature-more" @click="$router.push('/novel-history')">
            全部
          </el-link>
        </div>
      </template>
      <el-table :data="recentTasks" size="default" stripe class="center-table">
        <el-table-column prop="title" label="标题" min-width="180">
          <template #default="{ row }">
            <el-link type="primary" @click="$router.push(`/novel-direct?id=${row.id}`)">{{ row.title }}</el-link>
          </template>
        </el-table-column>
        <el-table-column label="状态" width="150">
          <template #default="{ row }">
            <el-tag :type="statusType(row.status)" size="small" :effect="isRunning(row.status) ? 'dark' : 'light'">
              {{ isRunning(row.status) ? '⟳ ' : '' }}{{ statusTextOf(row.status) }}
            </el-tag>
          </template>
        </el-table-column>
        <el-table-column prop="checkOverall" label="自校验" width="90" />
        <el-table-column prop="summary" label="摘要" min-width="220" show-overflow-tooltip />
        <el-table-column label="创建时间" width="170">
          <template #default="{ row }">{{ fmtTime(row.createdAt) }}</template>
        </el-table-column>
        <el-table-column label="操作" width="160" align="center">
          <template #default="{ row }">
            <el-button size="small" text type="primary" @click="$router.push(`/novel-direct?id=${row.id}`)">查看流程</el-button>
            <el-button size="small" text type="success" @click="$router.push(`/novel-assets?id=${row.id}`)">资产明细</el-button>
          </template>
        </el-table-column>
        <template #empty><div class="empty-note">还没有任务，点右上角「去创作」新建一个吧</div></template>
      </el-table>
    </el-card>

    <!-- 套餐与配额 / 最近动态：次要信息 -->
    <el-row :gutter="16" class="card-gap">
      <el-col :span="10">
        <el-card shadow="never" class="fill-card">
          <template #header>
            <div class="card-header">
              <span>套餐与配额</span>
              <el-link type="primary" :underline="false" @click="$router.push('/billing')">管理订阅</el-link>
            </div>
          </template>
          <div class="quota-row">
            <span class="muted">当前套餐</span>
            <el-tag v-if="overview?.quota?.planCode" type="success">{{ overview.quota.planCode }}</el-tag>
            <el-tag v-else type="info">无生效套餐（按积分逐阶段计费）</el-tag>
          </div>
          <div class="quota-row">
            <span class="muted">积分余额</span>
            <span class="big-credit">{{ userStore.credits }}</span>
          </div>
          <div v-if="overview?.quota?.expiresAt" class="quota-row">
            <span class="muted">到期时间</span>
            <span>{{ formatTime(overview.quota.expiresAt) }}</span>
          </div>
          <el-alert v-if="overview?.quota?.note" type="info" :closable="false" style="margin-top: 12px">
            {{ overview.quota.note }}
          </el-alert>
        </el-card>
      </el-col>

      <el-col :span="14">
        <el-card shadow="never" class="fill-card">
          <template #header>
            <div class="card-header">
              <span>最近动态</span>
              <el-link type="primary" :underline="false" @click="$router.push('/notifications')">全部通知</el-link>
            </div>
          </template>
          <el-empty v-if="!activity.length" description="暂无动态" :image-size="60" />
          <el-timeline v-else>
            <el-timeline-item
              v-for="(a, i) in activity.slice(0, 8)"
              :key="i"
              :timestamp="relativeTime(a.at)"
              :type="a.direction === 'IN' ? 'success' : a.type === 'DISTRIBUTION' ? 'primary' : 'info'"
            >
              <span class="activity-title">{{ a.title }}</span>
              <span v-if="a.amount" class="mono" :style="{ color: a.direction === 'IN' ? '#67c23a' : '#f56c6c' }">
                {{ a.direction === 'IN' ? '+' : '-' }}{{ a.amount }}
              </span>
              <div v-if="a.detail" class="muted" style="font-size: 12px">{{ a.detail }}</div>
            </el-timeline-item>
          </el-timeline>
        </el-card>
      </el-col>
    </el-row>
  </div>
</template>

<script setup>
import { ref, computed, onMounted } from 'vue'
import { Refresh, Plus, Reading, CircleCheck, Loading, CircleClose, MagicStick } from '@element-plus/icons-vue'
import { workspaceApi } from '@/api/workspace'
import { marketApi } from '@/api/market'
import { novelDirectApi } from '@/api/novelDirect'
import { useUserStore } from '@/stores/user'
import PageHeader from '@/components/PageHeader.vue'
import { ROLES } from '@/utils/constants'
import { formatTime, relativeTime } from '@/utils/format'
import { isRunning, statusTextOf, statusType, fmtTime } from '@/utils/novelDirectStatus'

const userStore = useUserStore()
const loading = ref(false)
const overview = ref(null)   // 只取 quota（套餐配额）
const activity = ref([])
/** 小说直通任务（一次性拉前 100 条，前端聚合统计 + 取最近几条）。 */
const tasks = ref([])
/** 链路条的原料：市场雷达 / 自有 ROI / 自有观察明细。全部可缺省（接口挂了就降级显示）。 */
const pulse = ref({ radar: null, roi: null })
const ownObservations = ref([])

// ------------------------------------------------------------------ 任务统计

/** 小说直通任务统计（总数 / 进行中 / 成片完成 / 失败）。 */
const taskStats = computed(() => {
  const total = tasks.value.length
  const running = tasks.value.filter((t) => isRunning(t.status)).length
  const done = tasks.value.filter((t) => t.status === 'PRODUCTION_DONE').length
  const failed = tasks.value.filter((t) => ['FAILED', 'PRODUCTION_FAILED'].includes(t.status)).length
  return { total, running, done, failed }
})

const statCards = computed(() => {
  const st = taskStats.value
  return [
    { label: '任务总数', value: st.total, icon: Reading, color: '#409eff' },
    { label: '进行中', value: st.running, icon: Loading, color: '#e6a23c' },
    { label: '成片完成', value: st.done, icon: CircleCheck, color: '#67c23a' },
    { label: '失败', value: st.failed, icon: CircleClose, color: '#f56c6c' },
  ]
})

/** 最近任务：工作台只摆前 5 条，全量去「历史任务」页。 */
const recentTasks = computed(() => tasks.value.slice(0, 5))

// ------------------------------------------------------------------ 生产链路

/**
 * 链路三段的状态摘要（调研 → 创作 → 反馈）。
 * 每段都必须给出**拿不到数据时的诚实说法**（"暂无数据"/"暂无观察"），而不是显示 0。
 */
const chainStages = computed(() => {
  const st = taskStats.value
  const fresh = pulse.value.radar?.freshness
  const topGenre = (pulse.value.radar?.topGenres || [])[0]
  const roi = pulse.value.roi

  return [
    {
      key: 'research',
      step: '①',
      name: '调研选题',
      to: '/market',
      value: fresh?.itemCount ? `${fresh.itemCount} 部在榜` : '暂无数据',
      detail: topGenre ? `榜首题材 ${topGenre.genre} · ${topGenre.titles} 部` : '去「市场看盘」触发一次采集',
    },
    {
      key: 'create',
      step: '②',
      name: '创作生产',
      to: '/novel-direct',
      value: st.running ? `${st.running} 个在跑` : '当前无生产',
      detail: `共 ${st.total} 个任务 · 成片完成 ${st.done}`,
    },
    {
      key: 'feedback',
      step: '③',
      name: '数据反馈',
      to: '/market',
      value: roi?.roi != null ? `平均 ROI ${roi.roi.toFixed(2)}` : '暂无观察',
      detail: roi?.hasData
        ? `${roi.samples} 条观察样本${roi.isMock ? ` · 含 ${roi.demoSamples} 条演示` : ''}`
        : '在「市场看盘·自有发行观察」录入',
    },
  ]
})

/**
 * 按题材聚合自有发行的平均 ROI（只算有 ROI 的样本）。
 */
const genreRoi = computed(() => {
  const map = {}
  for (const o of ownObservations.value) {
    if (!o?.genre || o.roi == null) continue
    ;(map[o.genre] ||= []).push(o.roi)
  }
  return Object.entries(map)
    .map(([genre, list]) => ({
      genre,
      n: list.length,
      roi: list.reduce((a, b) => a + b, 0) / list.length,
    }))
    .sort((a, b) => b.roi - a.roi)
})

/**
 * 闭环建议：有自有 ROI 按 ROI 推荐；没有退回行业榜单，并明说依据是行业热度。
 */
const chainAdvice = computed(() => {
  const best = genreRoi.value[0]
  if (best) {
    const caveat = pulse.value.roi?.isMock ? `（含 ${pulse.value.roi.demoSamples} 条演示数据，仅示意）` : ''
    return `建议下一轮选题：${best.genre}（自有发行平均 ROI ${best.roi.toFixed(2)}，${best.n} 条样本）${caveat}`
  }
  const top = (pulse.value.radar?.topGenres || [])[0]
  if (top) {
    return `暂无自有发行 ROI 数据，仅按行业榜单参考：${top.genre} 在榜 ${top.titles} 部`
  }
  return ''
})

async function load() {
  loading.value = true
  try {
    const [ov, ac, nd] = await Promise.all([
      workspaceApi.overview().catch(() => null),
      workspaceApi.activity().catch(() => []),
      novelDirectApi.list(1, 100).catch(() => ({ items: [], total: 0 })),
    ])
    overview.value = ov
    activity.value = Array.isArray(ac) ? ac : ac?.items || []
    tasks.value = nd.items || []
  } finally {
    loading.value = false
  }
  // 链路条横跨市场与自有观察两个域，任一域抖动都不该让整个工作台报错
  loadChain()
}

async function loadChain() {
  const [radar, roi, own] = await Promise.all([
    marketApi.radar().catch(() => null),
    marketApi.ownRoi().catch(() => null),
    marketApi.ownList().catch(() => []),
  ])
  pulse.value = { radar, roi }
  ownObservations.value = Array.isArray(own) ? own : own?.items || []
}

onMounted(async () => {
  await userStore.fetchMe().catch(() => {})
  load()
})
</script>

<style scoped>
.stat-card {
  display: flex;
}
.stat-card :deep(.el-card__body) {
  display: flex;
  align-items: center;
  gap: 14px;
  width: 100%;
}
.stat-icon {
  font-size: 32px;
}
.stat-label {
  font-size: 12px;
  color: #909399;
}
.stat-value {
  font-size: 22px;
  font-weight: 600;
}
.card-header {
  display: flex;
  align-items: center;
  justify-content: space-between;
}
.quota-row {
  display: flex;
  align-items: center;
  justify-content: space-between;
  padding: 8px 0;
}
.big-credit {
  font-size: 22px;
  font-weight: 700;
  color: #e6a23c;
}
.activity-title {
  font-weight: 500;
  margin-right: 8px;
}
.fill-card {
  height: 100%;
}

/* ---- 生产链路 ---- */
.chain-card :deep(.el-card__header) {
  padding: 12px 20px;
}
.chain-grid {
  display: grid;
  grid-template-columns: repeat(3, minmax(0, 1fr));
  gap: 12px;
}
.chain-item {
  border: 1px solid var(--el-border-color-lighter);
  border-radius: 8px;
  padding: 10px 12px;
  cursor: pointer;
  transition: border-color 0.2s, background 0.2s;
}
.chain-item:hover,
.chain-item:focus-visible {
  border-color: var(--el-color-primary);
  background: var(--el-color-primary-light-9);
  outline: none;
}
.chain-step {
  font-size: 12px;
  font-weight: 600;
  color: var(--el-color-primary);
}
.chain-value {
  font-size: 16px;
  font-weight: 600;
  margin: 6px 0 2px;
}
.chain-detail {
  font-size: 12px;
  line-height: 1.5;
  color: #909399;
}
.chain-advice {
  display: flex;
  align-items: center;
  gap: 6px;
  margin-top: 12px;
  padding-top: 10px;
  border-top: 1px solid var(--el-border-color-lighter);
  font-size: 13px;
  color: var(--el-color-primary);
}

/* ---- 任务主体 ---- */
.feature-card {
  border-top: 3px solid var(--el-color-primary);
}
.feature-card :deep(.el-card__header) {
  padding: 14px 20px;
  background: var(--el-color-primary-light-9);
  border-bottom: 1px solid var(--el-color-primary-light-7);
}
.feature-header {
  display: grid;
  grid-template-columns: 1fr auto 1fr;
  align-items: center;
}
.feature-title {
  grid-column: 2;
  justify-self: center;
  font-size: 18px;
  font-weight: 700;
  letter-spacing: 1px;
  color: var(--el-color-primary);
}
.feature-more {
  grid-column: 3;
  justify-self: end;
}
.center-table :deep(.el-table__cell) {
  text-align: center;
}
</style>
