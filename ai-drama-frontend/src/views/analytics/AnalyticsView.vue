<template>
  <div class="page" v-loading="loading">
    <PageHeader title="数据分析" subtitle="累计指标 / 趋势 / 逐场流失 / 平台拆分 —— 没有快照就如实说没有，不造平滑假曲线">
      <template #actions>
        <el-select v-model="projectId" placeholder="选择剧目" style="width: 220px" @change="loadAll">
          <el-option v-for="p in projects" :key="p.id" :label="p.title" :value="p.id" />
        </el-select>
        <el-select v-model="days" style="width: 120px" @change="loadAll">
          <el-option label="近 7 天" :value="7" />
          <el-option label="近 30 天" :value="30" />
          <el-option label="近 90 天" :value="90" />
        </el-select>
        <el-button :icon="Refresh" @click="loadAll">刷新</el-button>
      </template>
    </PageHeader>

    <el-empty v-if="!projectId" description="请先选择一个剧目" />

    <template v-else>
      <!-- 数据来源必须先说：这一页的数字会被当成"量到的"读，不标来源就等于把模拟值当真值用 -->
      <el-alert
        v-if="overview?.isMock"
        type="warning"
        :closable="false"
        show-icon
        style="margin-bottom: 16px"
        title="当前指标来自模拟数据源（非平台真实回传）"
      >
        <template #default>
          数据源：{{ (overview.providers || []).join('、') }}。这些数字由插件按剧目确定性生成，
          用于打通链路与演示，<b>不可作为投放决策依据</b>；接上真实埋点源后此提示会自动消失。
        </template>
      </el-alert>

      <!-- 全局概览 -->
      <el-row :gutter="12" class="stat-row">
        <el-col :span="6">
          <el-card shadow="never" class="stat-card">
            <div class="stat-label">播放量</div>
            <div class="stat-value">{{ fmtNum(overview?.totals?.views) }}</div>
          </el-card>
        </el-col>
        <el-col :span="6">
          <el-card shadow="never" class="stat-card">
            <div class="stat-label">点赞</div>
            <div class="stat-value">{{ fmtNum(overview?.totals?.likes) }}</div>
          </el-card>
        </el-col>
        <el-col :span="6">
          <el-card shadow="never" class="stat-card">
            <div class="stat-label">平均完播率</div>
            <div class="stat-value">{{ pct(overview?.totals?.avgCompletionRate) }}</div>
          </el-card>
        </el-col>
        <el-col :span="6">
          <el-card shadow="never" class="stat-card">
            <div class="stat-label">累计收入</div>
            <div class="stat-value">{{ centsToYuan(overview?.totals?.revenueCents) }}</div>
          </el-card>
        </el-col>
      </el-row>

      <el-alert
        v-if="overview && !overview.hasData"
        type="warning"
        :closable="false"
        show-icon
        style="margin-bottom: 16px"
        :title="overview.empty || '暂无指标快照'"
      />

      <!-- 趋势 -->
      <el-card shadow="never" class="block">
        <template #header>
          <div class="card-head">
            <span>指标趋势</span>
            <el-tag v-if="trend" effect="plain" size="small">
              窗口 {{ trend.windowDays }} 天 · {{ trend.from }} ~ {{ trend.to }}
            </el-tag>
          </div>
        </template>
        <el-empty v-if="!trend?.points?.length" description="窗口内暂无按日快照" :image-size="60" />
        <div v-else class="trend-chart">
          <div v-for="(pt, i) in trend.points" :key="i" class="trend-col" :title="`${pt.date}\n播放 ${pt.views}\n完播 ${pct(pt.completionRate)}`">
            <div class="trend-bar" :style="{ height: barHeight(pt.views) }"></div>
            <div class="trend-date">{{ shortDate(pt.date) }}</div>
          </div>
        </div>
      </el-card>

      <el-row :gutter="16">
        <!-- 逐场流失 -->
        <el-col :span="14">
          <el-card shadow="never" class="block">
            <template #header>
              <div class="card-head">
                <span>逐场流失点</span>
                <el-tag v-if="dropoff?.estimate" type="info" size="small" effect="plain">估算口径</el-tag>
              </div>
            </template>
            <el-alert
              v-if="dropoff && !dropoff.hasData"
              type="info"
              :closable="false"
              :title="dropoff.empty"
              style="margin-bottom: 12px"
            />
            <el-table v-else :data="dropoff?.items || []" size="small" stripe max-height="360">
              <el-table-column label="集/场" width="80">
                <template #default="{ row }">E{{ row.episodeNo }}S{{ row.sceneNo }}</template>
              </el-table-column>
              <el-table-column prop="sceneHeading" label="场景" min-width="180" show-overflow-tooltip />
              <el-table-column label="到达" width="90">
                <template #default="{ row }">{{ fmtNum(row.reached) }}</template>
              </el-table-column>
              <el-table-column label="流失" width="90">
                <template #default="{ row }">{{ fmtNum(row.dropped) }}</template>
              </el-table-column>
              <el-table-column label="流失率" width="120">
                <template #default="{ row }">
                  <el-progress
                    :percentage="Math.min(100, Math.round((row.dropRate || 0) * 100))"
                    :stroke-width="10"
                    :show-text="false"
                    :status="(row.dropRate || 0) > 0.3 ? 'exception' : undefined"
                  />
                  <span class="mini">{{ pct(row.dropRate) }}</span>
                </template>
              </el-table-column>
            </el-table>
          </el-card>
        </el-col>

        <!-- 平台拆分 -->
        <el-col :span="10">
          <el-card shadow="never" class="block">
            <template #header><span>平台拆分</span></template>
            <el-table :data="platforms?.platforms || []" size="small" stripe>
              <el-table-column prop="platform" label="平台" min-width="110" />
              <el-table-column label="播放" width="100">
                <template #default="{ row }">{{ fmtNum(row.views) }}</template>
              </el-table-column>
              <el-table-column label="收入" width="110">
                <template #default="{ row }">{{ centsToYuan(row.revenueCents) }}</template>
              </el-table-column>
              <el-table-column prop="days" label="天数" width="70" />
              <template #empty><div class="empty-note">暂无平台数据</div></template>
            </el-table>
          </el-card>

          <el-card shadow="never" class="block">
            <template #header><span>分集汇总</span></template>
            <el-table :data="overview?.perEpisode || []" size="small" stripe max-height="240">
              <el-table-column label="集" width="60">
                <template #default="{ row }">E{{ row.episodeNo }}</template>
              </el-table-column>
              <el-table-column label="播放" width="90">
                <template #default="{ row }">{{ fmtNum(row.views) }}</template>
              </el-table-column>
              <el-table-column label="完播" width="90">
                <template #default="{ row }">{{ pct(row.avgCompletionRate) }}</template>
              </el-table-column>
              <el-table-column label="收入">
                <template #default="{ row }">{{ centsToYuan(row.revenueCents) }}</template>
              </el-table-column>
              <template #empty><div class="empty-note">暂无分集数据</div></template>
            </el-table>
          </el-card>
        </el-col>
      </el-row>
    </template>
  </div>
</template>

<script setup>
import { ref, computed, onMounted } from 'vue'
import { Refresh } from '@element-plus/icons-vue'
import { analyticsApi } from '@/api/market'
import { dramaApi } from '@/api/drama'
import PageHeader from '@/components/PageHeader.vue'
import { centsToYuan } from '@/utils/format'

const loading = ref(false)
const projects = ref([])
const projectId = ref('')
const days = ref(30)
const overview = ref(null)
const trend = ref(null)
const dropoff = ref(null)
const platforms = ref(null)

const maxViews = computed(() => {
  const pts = trend.value?.points || []
  return Math.max(1, ...pts.map((p) => p.views || 0))
})

function barHeight(v) {
  const ratio = (v || 0) / maxViews.value
  return `${Math.max(2, Math.round(ratio * 100))}%`
}

function shortDate(d) {
  if (!d) return ''
  return String(d).slice(5)
}

function fmtNum(v) {
  if (v == null) return '—'
  return Number(v).toLocaleString('zh-CN')
}

function pct(v) {
  if (v == null) return '—'
  return `${(Number(v) * 100).toFixed(1)}%`
}

async function loadProjects() {
  try {
    const res = await dramaApi.list()
    projects.value = Array.isArray(res) ? res : res?.items || []
    if (!projectId.value && projects.value.length) {
      projectId.value = projects.value[0].id
    }
  } catch {
    projects.value = []
  }
}

async function loadAll() {
  if (!projectId.value) return
  loading.value = true
  try {
    const [ov, tr, dr, pf] = await Promise.all([
      analyticsApi.overview(projectId.value).catch(() => null),
      analyticsApi.trend(projectId.value, days.value).catch(() => null),
      analyticsApi.dropoff(projectId.value).catch(() => null),
      analyticsApi.platforms(projectId.value).catch(() => null),
    ])
    overview.value = ov
    trend.value = tr
    dropoff.value = dr
    platforms.value = pf
  } finally {
    loading.value = false
  }
}

onMounted(async () => {
  await loadProjects()
  await loadAll()
})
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
.block {
  margin-bottom: 16px;
}
.card-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
}
.trend-chart {
  display: flex;
  align-items: flex-end;
  gap: 4px;
  height: 180px;
  padding: 8px 0;
  overflow-x: auto;
}
.trend-col {
  flex: 0 0 26px;
  height: 100%;
  display: flex;
  flex-direction: column;
  justify-content: flex-end;
  align-items: center;
}
.trend-bar {
  width: 16px;
  background: var(--el-color-primary);
  border-radius: 3px 3px 0 0;
  min-height: 2px;
  transition: height 0.3s;
}
.trend-date {
  font-size: 10px;
  color: var(--el-text-color-secondary);
  margin-top: 4px;
  white-space: nowrap;
}
.mini {
  font-size: 11px;
  color: var(--el-text-color-secondary);
  margin-left: 4px;
}
.empty-note {
  padding: 16px;
  color: var(--el-text-color-secondary);
  font-size: 13px;
}
.mono {
  font-family: Consolas, Monaco, monospace;
}
</style>
