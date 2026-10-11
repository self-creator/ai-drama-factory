<template>
  <div class="page" v-loading="loading">
    <PageHeader title="站内通知" :subtitle="`共 ${list.length} 条 · 未读 ${unread} 条`">
      <template #actions>
        <el-button :icon="Refresh" @click="load">刷新</el-button>
        <el-button :icon="Select" :disabled="!unread" @click="markAll">全部已读</el-button>
        <el-button type="danger" plain :icon="Delete" :disabled="!list.length" @click="clearAll">清空</el-button>
      </template>
    </PageHeader>

    <el-card shadow="never">
      <el-radio-group v-model="filter" size="small" style="margin-bottom: 12px">
        <el-radio-button label="all">全部</el-radio-button>
        <el-radio-button label="unread">未读</el-radio-button>
      </el-radio-group>

      <el-empty v-if="!filtered.length" description="暂无通知" :image-size="80" />
      <div v-else class="notice-list">
        <div
          v-for="n in filtered"
          :key="n.id"
          class="notice-item"
          :class="{ unread: !n.read }"
          @click="openDetail(n)"
        >
          <div class="notice-dot" :class="`lv-${(n.level || 'INFO').toLowerCase()}`"></div>
          <div class="notice-main">
            <div class="notice-title">
              <el-tag size="small" :type="levelTag(n.level)" effect="plain">{{ n.level || 'INFO' }}</el-tag>
              <span class="title-text">{{ n.title }}</span>
              <el-badge v-if="!n.read" is-dot type="danger" />
            </div>
            <div class="notice-body">{{ n.body }}</div>
          </div>
          <div class="notice-time">{{ relativeTime(n.createdAt) }}</div>
        </div>
      </div>
    </el-card>

    <el-dialog v-model="detailDialog" :title="current?.title" width="560px">
      <div class="detail-meta">
        <el-tag size="small" :type="levelTag(current?.level)" effect="plain">{{ current?.level }}</el-tag>
        <span class="muted">{{ formatTime(current?.createdAt) }}</span>
      </div>
      <p class="detail-body">{{ current?.body }}</p>
      <div v-if="current?.refId" class="detail-ref">
        关联对象：<span class="mono">{{ current.refId }}</span>
        <el-button size="small" text type="primary" @click="gotoRef(current.refId)">查看</el-button>
      </div>
      <template #footer>
        <el-button @click="detailDialog = false">关闭</el-button>
        <el-button v-if="current && !current.read" type="primary" @click="markOne(current)">标记已读</el-button>
      </template>
    </el-dialog>
  </div>
</template>

<script setup>
import { ref, computed, onMounted } from 'vue'
import { useRouter } from 'vue-router'
import { ElMessage, ElMessageBox } from 'element-plus'
import { Refresh, Select, Delete } from '@element-plus/icons-vue'
import { notificationApi } from '@/api/workspace'
import { useNotificationStore } from '@/stores/notification'
import PageHeader from '@/components/PageHeader.vue'
import { formatTime, relativeTime } from '@/utils/format'

const router = useRouter()
const noticeStore = useNotificationStore()
const loading = ref(false)
const list = ref([])
const unread = ref(0)
const filter = ref('all')
const detailDialog = ref(false)
const current = ref(null)

const filtered = computed(() =>
  filter.value === 'unread' ? list.value.filter((n) => !n.read) : list.value
)

function levelTag(level) {
  return { ERROR: 'danger', WARN: 'warning', SUCCESS: 'success', INFO: 'info' }[level] || 'info'
}

async function load() {
  loading.value = true
  try {
    const res = await notificationApi.list()
    list.value = res?.items || []
    unread.value = res?.unread ?? 0
    noticeStore.unread = unread.value
  } finally {
    loading.value = false
  }
}

function openDetail(n) {
  current.value = n
  detailDialog.value = true
}

async function markOne(n) {
  await notificationApi.markRead(n.id)
  n.read = true
  unread.value = Math.max(0, unread.value - 1)
  noticeStore.unread = unread.value
  ElMessage.success('已标记已读')
}

async function markAll() {
  await notificationApi.markAllRead()
  list.value.forEach((n) => (n.read = true))
  unread.value = 0
  noticeStore.unread = 0
  ElMessage.success('已全部标记已读')
}

function clearAll() {
  ElMessageBox.confirm('确定清空全部通知？此操作不可撤销。', '清空确认', { type: 'warning' })
    .then(async () => {
      await notificationApi.clear()
      list.value = []
      unread.value = 0
      noticeStore.unread = 0
      ElMessage.success('已清空')
    })
    .catch(() => {})
}

function gotoRef(refId) {
  // 站内通知 refId 指向 novel-direct 项目（分镜完成/素材完成/成片完成等里程碑通知，
  // 后端 NotificationListener 用 String.valueOf(projectId) 落库）。
  // 曾跳 drama-detail，但该路由已被 novel-direct 流程取代、路由表里已不存在，导致查看按钮静默失效。
  if (refId) {
    detailDialog.value = false
    router.push({ name: 'novel-direct', query: { id: refId } })
  }
}

onMounted(load)
</script>

<style scoped>
.notice-list {
  display: flex;
  flex-direction: column;
}
.notice-item {
  display: flex;
  align-items: flex-start;
  gap: 12px;
  padding: 14px 12px;
  border-bottom: 1px solid var(--el-border-color-lighter);
  cursor: pointer;
  transition: background 0.15s;
}
.notice-item:hover {
  background: var(--el-fill-color-light);
}
.notice-item.unread {
  background: var(--el-color-primary-light-9);
}
.notice-dot {
  width: 8px;
  height: 8px;
  border-radius: 50%;
  margin-top: 7px;
  flex-shrink: 0;
  background: var(--el-color-info);
}
.notice-dot.lv-error {
  background: var(--el-color-danger);
}
.notice-dot.lv-warn {
  background: var(--el-color-warning);
}
.notice-dot.lv-success {
  background: var(--el-color-success);
}
.notice-main {
  flex: 1;
  min-width: 0;
}
.notice-title {
  display: flex;
  align-items: center;
  gap: 8px;
  font-weight: 600;
  font-size: 14px;
}
.title-text {
  flex: 1;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.notice-body {
  font-size: 13px;
  color: var(--el-text-color-secondary);
  margin-top: 4px;
  overflow: hidden;
  text-overflow: ellipsis;
  display: -webkit-box;
  -webkit-line-clamp: 2;
  -webkit-box-orient: vertical;
}
.notice-time {
  font-size: 12px;
  color: var(--el-text-color-secondary);
  flex-shrink: 0;
  padding-top: 2px;
}
.detail-meta {
  display: flex;
  align-items: center;
  gap: 10px;
  margin-bottom: 12px;
}
.detail-body {
  font-size: 14px;
  line-height: 1.7;
  white-space: pre-wrap;
  margin: 0 0 16px;
}
.detail-ref {
  font-size: 13px;
  color: var(--el-text-color-secondary);
  padding-top: 12px;
  border-top: 1px solid var(--el-border-color-lighter);
}
.muted {
  color: var(--el-text-color-secondary);
  font-size: 12px;
}
.mono {
  font-family: Consolas, Monaco, monospace;
}
</style>
