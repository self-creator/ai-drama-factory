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

    <!-- 我的项目 -->
    <el-card shadow="never">
      <template #header>
        <div class="card-header">
          <span>我的剧集项目</span>
          <el-link type="primary" :underline="false" @click="$router.push('/dramas')">全部</el-link>
        </div>
      </template>
      <el-table :data="projects" size="small" stripe>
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
        <template #empty><div class="empty-note">还没有项目，去「剧目管理」创建一个吧</div></template>
      </el-table>
    </el-card>
  </div>
</template>

<script setup>
import { ref, computed, onMounted } from 'vue'
import { Refresh, Plus, Film, CircleCheck, Loading, Coin } from '@element-plus/icons-vue'
import { workspaceApi } from '@/api/workspace'
import { useUserStore } from '@/stores/user'
import PageHeader from '@/components/PageHeader.vue'
import { PROJECT_STATUS_LABELS, PROJECT_STATUS_TAG, ROLES } from '@/utils/constants'
import { formatTime, relativeTime } from '@/utils/format'

const userStore = useUserStore()
const loading = ref(false)
const overview = ref(null)
const projects = ref([])
const activity = ref([])

const statCards = computed(() => {
  const st = overview.value?.stats || {}
  return [
    { label: '项目总数', value: st.totalProjects ?? 0, icon: Film, color: '#409eff' },
    { label: '生产中', value: st.running ?? 0, icon: Loading, color: '#e6a23c' },
    { label: '已完成', value: st.completed ?? 0, icon: CircleCheck, color: '#67c23a' },
    { label: '累计消耗积分', value: st.creditsConsumed ?? 0, icon: Coin, color: '#f56c6c' },
  ]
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
</style>
