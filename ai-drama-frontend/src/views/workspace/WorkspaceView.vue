<template>
  <div class="page" v-loading="loading">
    <PageHeader title="我的工作台" :subtitle="`${userStore.displayName} · ${ROLES[userStore.role] || ''}`">
      <template #actions>
        <el-button :icon="Refresh" @click="load">刷新</el-button>
        <el-button type="primary" :icon="Plus" @click="$router.push('/dramas')">去创作</el-button>
      </template>
    </PageHeader>

    <!-- 统计卡片 -->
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

    <!-- 生产链路：调研 → 创作 → 发布 → 反馈。
         与统计卡片同属"概览层"（剧集仍是页面内容主体），所以紧贴统计卡片、位于剧集之前。
         只做**只读摘要 + 跳转** —— 触发采集 / 记录观察要 ADMIN、EDITOR，
         而工作台全员可见，把写操作搬进来等于在首页开了个权限口子。 -->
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
      <!-- 闭环就靠这一行：没有它，上面四格只是四个并排的链接 -->
      <div v-if="chainAdvice" class="chain-advice">
        <el-icon><MagicStick /></el-icon>
        <span>{{ chainAdvice }}</span>
      </div>
    </el-card>

    <!-- 我的剧集项目：页面主体，置顶突出 -->
    <el-card shadow="never" class="card-gap feature-card">
      <template #header>
        <div class="feature-header">
          <span class="feature-title">我的剧集项目</span>
          <el-link type="primary" :underline="false" class="feature-more" @click="$router.push('/dramas')">
            全部
          </el-link>
        </div>
      </template>
      <el-table :data="projects" size="default" stripe class="center-table">
        <el-table-column prop="title" label="剧名" min-width="160">
          <template #default="{ row }">
            <el-link type="primary" @click="$router.push(`/dramas/${row.id}`)">{{ row.title }}</el-link>
          </template>
        </el-table-column>
        <el-table-column label="状态" width="130">
          <template #default="{ row }">
            <el-tag :type="PROJECT_STATUS_TAG[row.status]" size="small">
              {{ PROJECT_STATUS_LABELS[row.status] || row.status }}
            </el-tag>
          </template>
        </el-table-column>
        <el-table-column prop="episodeCount" label="集数" width="70" />
        <el-table-column prop="creditsConsumed" label="消耗积分" width="100" />
        <el-table-column label="创建时间" width="170">
          <template #default="{ row }">{{ formatTime(row.createdAt) }}</template>
        </el-table-column>
        <!-- 成片下载：只给真出了成片的项目，按集选。没成片就不摆按钮 -->
        <el-table-column label="成片" width="140">
          <template #default="{ row }">
            <el-dropdown v-if="filmsOf(row).length" @command="(eid) => downloadFilm(row, eid)">
              <el-button size="small" type="primary" plain>
                下载成片<el-icon><ArrowDown /></el-icon>
              </el-button>
              <template #dropdown>
                <el-dropdown-menu>
                  <el-dropdown-item v-for="ep in filmsOf(row)" :key="ep.id" :command="ep.id">
                    第 {{ ep.episodeNo }} 集
                  </el-dropdown-item>
                </el-dropdown-menu>
              </template>
            </el-dropdown>
            <span v-else class="muted">—</span>
          </template>
        </el-table-column>
        <template #empty><div class="empty-note">还没有项目，去「剧目管理」创建一个吧</div></template>
      </el-table>
    </el-card>

    <!-- 套餐与配额 / 最近动态：次要信息，下沉到剧集下方 -->
    <el-row :gutter="16" class="card-gap">
      <!-- 套餐与配额 -->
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

      <!-- 通知预览 -->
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
import { Refresh, Plus, Film, CircleCheck, Loading, Coin, ArrowDown, MagicStick } from '@element-plus/icons-vue'
import { workspaceApi } from '@/api/workspace'
import { dramaApi, exportApi } from '@/api/drama'
import { marketApi } from '@/api/market'
import { distributionApi } from '@/api/distribution'
import { downloadWithAuth, safeFileName } from '@/utils/download'
import { useUserStore } from '@/stores/user'
import PageHeader from '@/components/PageHeader.vue'
import { PROJECT_STATUS_LABELS, PROJECT_STATUS_TAG, ROLES } from '@/utils/constants'
import { formatTime, relativeTime } from '@/utils/format'

const userStore = useUserStore()
const loading = ref(false)
const overview = ref(null)
const projects = ref([])
const activity = ref([])
/** projectId → 该剧真出了成片的分集。目录里没有的项目不摆下载按钮。 */
const filmMap = ref({})
/** 链路条的原料：市场雷达 / 自有 ROI / 分发统计 / 自有观察明细。全部可缺省（接口挂了就降级显示）。 */
const pulse = ref({ radar: null, roi: null, distStats: null })
const ownObservations = ref([])

const statCards = computed(() => {
  const st = overview.value?.stats || {}
  return [
    { label: '项目总数', value: st.totalProjects ?? 0, icon: Film, color: '#409eff' },
    { label: '生产中', value: st.running ?? 0, icon: Loading, color: '#e6a23c' },
    { label: '已完成', value: st.completed ?? 0, icon: CircleCheck, color: '#67c23a' },
    { label: '累计消耗积分', value: st.creditsConsumed ?? 0, icon: Coin, color: '#f56c6c' },
  ]
})

// ------------------------------------------------------------------ 生产链路

/**
 * 链路四段的状态摘要。
 *
 * 每段都必须给出**拿不到数据时的诚实说法**（"暂无数据"/"暂无观察"），
 * 而不是显示 0 —— 0 是"确实是 0"，和"没采到/没录过"是两件事，
 * 后者显示成 0 会让用户以为市场真的没剧在榜。
 */
const chainStages = computed(() => {
  const st = overview.value?.stats || {}
  const fresh = pulse.value.radar?.freshness
  const topGenre = (pulse.value.radar?.topGenres || [])[0]
  const byStatus = pulse.value.distStats?.byStatus || {}
  const roi = pulse.value.roi
  const scheduled = byStatus.SCHEDULED ?? 0
  const failed = byStatus.FAILED ?? 0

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
      to: '/dramas',
      value: st.running ? `${st.running} 个在跑` : '当前无生产',
      detail: `共 ${st.totalProjects ?? 0} 个项目 · 已完成 ${st.completed ?? 0}`,
    },
    {
      key: 'publish',
      step: '③',
      name: '分发发布',
      to: '/distributions',
      value: `已发布 ${byStatus.PUBLISHED ?? 0} 条`,
      detail: failed ? `待发布 ${scheduled} 条 · 失败 ${failed} 条` : `待发布 ${scheduled} 条`,
    },
    {
      key: 'feedback',
      step: '④',
      name: '数据反馈',
      to: '/analytics',
      value: roi?.roi != null ? `平均 ROI ${roi.roi.toFixed(2)}` : '暂无观察',
      detail: roi?.hasData
        ? `${roi.samples} 条观察样本${roi.isMock ? ` · 含 ${roi.demoSamples} 条演示` : ''}`
        : '在「市场看盘·自有发行观察」录入',
    },
  ]
})

/**
 * 按题材聚合自有发行的平均 ROI（只算有 ROI 的样本）。
 *
 * 后端 /market/own 只给逐条的 roi，不给题材维度 —— 但这正是闭环要用的那张表：
 * "我拍过哪类题材最赚"。聚合放在前端是因为样本量就是"人手工录入的几十条"级别。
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
 * 闭环建议。
 *
 * 有自有 ROI → 按 ROI 推荐；没有 → 退回行业榜单，并**明说依据是行业热度**。
 * 不会把"行业榜在榜最多"包装成"你拍这个最赚"——那是两件事。
 */
const chainAdvice = computed(() => {
  const best = genreRoi.value[0]
  if (best) {
    // 演示数据算出来的 ROI 必须当场说明：否则"建议选题"会被当成真实经营结论，
    // 而这个建议恰恰是要拿去花钱拍戏的。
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
    const [ov, ps, ac] = await Promise.all([
      workspaceApi.overview().catch(() => null),
      workspaceApi.projects().catch(() => []),
      workspaceApi.activity().catch(() => []),
    ])
    overview.value = ov
    projects.value = (ov?.projects || ps || []).slice(0, 5)
    activity.value = Array.isArray(ac) ? ac : ac?.items || []
  } finally {
    loading.value = false
  }
  // 成片列表单独拉，不占首屏渲染——它是"想下才关心"的次要信息，
  // 失败也不该把整个工作台拖成错误态。
  loadFilms(projects.value)
  // 链路条同理：横跨市场/分发三个域，任何一个域抖动都不该让整个工作台报错
  loadChain()
}

// ------------------------------------------------------------------ 生产链路数据

/**
 * 链路条的原料来自四个接口，每个都独立 catch。
 *
 * 关键取舍：**不进 load() 的 Promise.all**。链路条是"想了解全貌才关心"的概况，
 * 为它一个接口失败就让整页 loading 转圈、甚至整页空白，代价太大。
 * 拿不到的那一段会自己降级成"暂无数据"，其余照常显示。
 */
async function loadChain() {
  const [radar, roi, distStats, own] = await Promise.all([
    marketApi.radar().catch(() => null),
    marketApi.ownRoi().catch(() => null),
    distributionApi.stats().catch(() => null),
    marketApi.ownList().catch(() => []),
  ])
  pulse.value = { radar, roi, distStats }
  ownObservations.value = Array.isArray(own) ? own : own?.items || []
}

// ------------------------------------------------------------------ 成片下载

function filmsOf(row) {
  return filmMap.value[row.id] || []
}

/** 只为列表里已完成的项目补查分集（列表只显示 5 条，不值得全量拉）。 */
async function loadFilms(list) {
  const targets = list.filter((p) => p.status === 'COMPLETED')
  if (!targets.length) {
    filmMap.value = {}
    return
  }
  const pairs = await Promise.all(
    targets.map(async (p) => {
      const eps = await dramaApi.episodes(p.id).catch(() => [])
      const films = (Array.isArray(eps) ? eps : eps?.items || []).filter((e) => e.filmUri)
      return [p.id, films]
    }),
  )
  filmMap.value = Object.fromEntries(pairs)
}

async function downloadFilm(row, eid) {
  const ep = filmsOf(row).find((e) => e.id === eid)
  await downloadWithAuth(
    exportApi.filmUrl(row.id, eid),
    safeFileName(`${row.title}-第${ep?.episodeNo ?? ''}集.mp4`),
  )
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

/* ---- 生产链路：与统计卡片同属概览层 ---- */
.chain-card :deep(.el-card__header) {
  padding: 12px 20px;
}
.chain-grid {
  display: grid;
  grid-template-columns: repeat(4, minmax(0, 1fr));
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
/* 闭环建议：视觉上与前四格分开，强调它是"结论"而非"状态" */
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
@media (max-width: 900px) {
  .chain-grid {
    grid-template-columns: repeat(2, minmax(0, 1fr));
  }
}

/* ---- 剧集主体：置顶强调 ---- */
/* 顶部主色描边 + 淡主色表头，让它成为页面视觉重心 */
.feature-card {
  border-top: 3px solid var(--el-color-primary);
}
.feature-card :deep(.el-card__header) {
  padding: 14px 20px;
  background: var(--el-color-primary-light-9);
  border-bottom: 1px solid var(--el-color-primary-light-7);
}
/* 三列栅格：左右各占 1fr，标题落在中间列 => 真居中，"全部"靠右不干扰 */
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
/* 满宽但内容居中：表头与单元格统一居中 */
.center-table :deep(.el-table__cell) {
  text-align: center;
}
</style>
