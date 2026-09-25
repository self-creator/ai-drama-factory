<template>
  <div class="page" v-loading="loading">
    <PageHeader title="分发管理" subtitle="多平台排期发布 · 平台按 platformId 归并">
      <template #actions>
        <el-button :icon="Refresh" @click="load">刷新</el-button>
        <el-button type="primary" :icon="Plus" @click="openCreate">新建排期单</el-button>
      </template>
    </PageHeader>

    <!-- 平台概览 -->
    <el-card shadow="never" class="card-gap">
      <template #header>
        <span>分发平台（同平台已按 platformId 归并，providers 列出所有实现插件）</span>
      </template>
      <div class="platform-grid">
        <div v-for="p in platforms" :key="p.platformId" class="platform-chip" :class="{ disabled: !p.ready }">
          <div class="platform-name">
            {{ p.displayName || p.platformId }}
            <el-tag size="small" :type="p.ready ? 'success' : 'info'" effect="plain">
              {{ p.ready ? '就绪' : '未配置' }}
            </el-tag>
          </div>
          <div class="mono platform-id">{{ p.platformId }}</div>
          <div class="muted providers">实现：{{ (p.providers || []).join(', ') || '—' }}</div>
        </div>
        <el-empty v-if="!platforms.length" description="未加载分发平台插件" :image-size="60" />
      </div>
    </el-card>

    <!-- 统计 -->
    <el-row :gutter="16" class="card-gap" v-if="stats">
      <el-col v-for="(v, k) in stats.byStatus || {}" :key="k" :span="4">
        <el-card shadow="never">
          <div class="mini-label">{{ DIST_STATUS_LABELS[k] || k }}</div>
          <div class="mini-value">{{ v }}</div>
        </el-card>
      </el-col>
    </el-row>

    <!-- 排期单列表 -->
    <el-card shadow="never">
      <el-table :data="list" size="small" stripe>
        <el-table-column prop="title" label="标题" min-width="160" />
        <el-table-column prop="platformId" label="平台" width="140" />
        <el-table-column label="状态" width="110">
          <template #default="{ row }">
            <el-tag :type="DIST_STATUS_TAG[row.status]" size="small">
              {{ DIST_STATUS_LABELS[row.status] || row.status }}
            </el-tag>
          </template>
        </el-table-column>
        <el-table-column prop="episodeNo" label="集" width="60" />
        <el-table-column prop="attempts" label="尝试" width="70" />
        <el-table-column label="排期时间" width="170">
          <template #default="{ row }">{{ row.scheduledAt ? formatTime(row.scheduledAt) : '立即' }}</template>
        </el-table-column>
        <el-table-column label="错误" min-width="160">
          <template #default="{ row }">
            <span v-if="row.lastError" class="error-text">{{ row.lastError }}</span>
            <span v-else class="muted">—</span>
          </template>
        </el-table-column>
        <el-table-column label="操作" width="200" fixed="right">
          <template #default="{ row }">
            <el-button
              v-if="['DRAFT', 'SCHEDULED', 'FAILED'].includes(row.status)"
              size="small"
              type="primary"
              @click="publish(row)"
            >
              立即发布
            </el-button>
            <el-link v-if="row.permalink" :href="row.permalink" target="_blank" type="primary" style="margin: 0 8px">
              查看
            </el-link>
            <el-button
              v-if="!['PUBLISHED', 'CANCELLED'].includes(row.status)"
              size="small"
              @click="cancel(row)"
            >
              取消
            </el-button>
          </template>
        </el-table-column>
        <template #empty><div class="empty-note">暂无排期单</div></template>
      </el-table>
    </el-card>

    <!-- 新建排期单 -->
    <el-dialog v-model="dialog" title="新建排期单" width="520px">
      <el-form ref="formRef" :model="form" :rules="rules" label-width="100px">
        <el-form-item label="剧目" prop="projectId">
          <el-select v-model="form.projectId" filterable placeholder="选择剧目" style="width: 100%" @change="onProjectChange">
            <el-option v-for="p in dramas" :key="p.id" :label="p.title" :value="p.id" />
          </el-select>
        </el-form-item>
        <el-form-item label="分集" prop="episodeId">
          <el-select v-model="form.episodeId" placeholder="选择分集" style="width: 100%" :disabled="!form.projectId">
            <el-option v-for="e in episodes" :key="e.id" :label="`第 ${e.episodeNo} 集 ${e.title || ''}`" :value="e.id" />
          </el-select>
        </el-form-item>
        <el-form-item label="平台" prop="platformId">
          <el-select v-model="form.platformId" placeholder="选择平台" style="width: 100%">
            <el-option
              v-for="p in readyPlatforms"
              :key="p.platformId"
              :label="p.displayName || p.platformId"
              :value="p.platformId"
            />
          </el-select>
        </el-form-item>
        <el-form-item label="标题">
          <el-input v-model="form.title" placeholder="留空则用剧名" />
        </el-form-item>
        <el-form-item label="排期时间">
          <el-date-picker
            v-model="form.scheduledAt"
            type="datetime"
            placeholder="留空则立即发布"
            style="width: 100%"
          />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="dialog = false">取消</el-button>
        <el-button type="primary" :loading="creating" @click="create">创建</el-button>
      </template>
    </el-dialog>
  </div>
</template>

<script setup>
import { ref, reactive, computed, onMounted } from 'vue'
import { ElMessage } from 'element-plus'
import { Refresh, Plus } from '@element-plus/icons-vue'
import { distributionApi } from '@/api/distribution'
import { dramaApi } from '@/api/drama'
import PageHeader from '@/components/PageHeader.vue'
import { DIST_STATUS_LABELS, DIST_STATUS_TAG } from '@/utils/constants'
import { formatTime } from '@/utils/format'

const loading = ref(false)
const list = ref([])
const platforms = ref([])
const stats = ref(null)
const dramas = ref([])
const episodes = ref([])
const dialog = ref(false)
const creating = ref(false)
const formRef = ref()

const form = reactive({
  projectId: '',
  episodeId: '',
  platformId: '',
  title: '',
  scheduledAt: null,
})

const rules = {
  projectId: [{ required: true, message: '请选择剧目', trigger: 'change' }],
  episodeId: [{ required: true, message: '请选择分集', trigger: 'change' }],
  platformId: [{ required: true, message: '请选择平台', trigger: 'change' }],
}

const readyPlatforms = computed(() => platforms.value.filter((p) => p.ready))

async function load() {
  loading.value = true
  try {
    const [pl, ls, st] = await Promise.all([
      distributionApi.platforms().catch(() => ({ platforms: [] })),
      distributionApi.list().catch(() => []),
      distributionApi.stats().catch(() => null),
    ])
    platforms.value = pl?.platforms || []
    list.value = Array.isArray(ls) ? ls : ls?.items || []
    stats.value = st
  } finally {
    loading.value = false
  }
}

async function openCreate() {
  dialog.value = true
  form.projectId = ''
  form.episodeId = ''
  form.platformId = ''
  form.title = ''
  form.scheduledAt = null
  if (!dramas.value.length) {
    dramas.value = (await dramaApi.list().catch(() => [])) || []
  }
}

async function onProjectChange(id) {
  form.episodeId = ''
  episodes.value = (await dramaApi.episodes(id).catch(() => [])) || []
}

async function create() {
  await formRef.value?.validate().catch(() => Promise.reject())
  creating.value = true
  try {
    await distributionApi.create({
      projectId: form.projectId,
      episodeId: form.episodeId,
      platformId: form.platformId,
      title: form.title || undefined,
      scheduledAt: form.scheduledAt ? new Date(form.scheduledAt).toISOString() : undefined,
    })
    ElMessage.success('已创建排期单')
    dialog.value = false
    load()
  } catch {
    /* http 层提示 */
  } finally {
    creating.value = false
  }
}

async function publish(row) {
  const d = await distributionApi.publish(row.id)
  ElMessage.success(d?.message || '已提交发布')
  load()
}

async function cancel(row) {
  await distributionApi.cancel(row.id)
  ElMessage.success('已取消')
  load()
}

onMounted(load)
</script>

<style scoped>
.platform-grid {
  display: grid;
  grid-template-columns: repeat(auto-fill, minmax(220px, 1fr));
  gap: 12px;
}
.platform-chip {
  border: 1px solid #ebeef5;
  border-radius: 8px;
  padding: 12px;
}
.platform-chip.disabled {
  opacity: 0.6;
}
.platform-name {
  display: flex;
  align-items: center;
  gap: 8px;
  font-weight: 600;
  margin-bottom: 4px;
}
.platform-id {
  color: #909399;
}
.providers {
  font-size: 12px;
  margin-top: 4px;
}
.mini-label {
  font-size: 12px;
  color: #909399;
}
.mini-value {
  font-size: 20px;
  font-weight: 600;
}
.error-text {
  color: #f56c6c;
  font-size: 12px;
}
</style>
