<template>
  <div class="page">
    <PageHeader title="剧目管理" :subtitle="`共 ${list.length} 个剧集项目`">
      <template #actions>
        <el-button :icon="Refresh" @click="load">刷新</el-button>
        <el-button type="primary" :icon="Plus" @click="dialog = true">新建剧集</el-button>
      </template>
    </PageHeader>

    <el-card shadow="never">
      <el-table v-loading="loading" :data="list" stripe style="width: 100%">
        <el-table-column prop="title" label="剧名" min-width="180">
          <template #default="{ row }">
            <el-link type="primary" @click="$router.push(`/dramas/${row.id}`)">{{ row.title }}</el-link>
          </template>
        </el-table-column>
        <el-table-column prop="theme" label="题材" width="120" />
        <el-table-column prop="style" label="风格" width="100" />
        <el-table-column label="状态" width="140">
          <template #default="{ row }">
            <el-tag :type="PROJECT_STATUS_TAG[row.status]" size="small">
              {{ PROJECT_STATUS_LABELS[row.status] || row.status }}
            </el-tag>
            <div v-if="row.status === 'RUNNING' && row.currentStage" class="mono muted" style="margin-top: 2px">
              {{ STAGE_LABELS[row.currentStage] || row.currentStage }}
            </div>
          </template>
        </el-table-column>
        <el-table-column label="集数" width="70">
          <template #default="{ row }">{{ row.episodeCount }}</template>
        </el-table-column>
        <el-table-column label="消耗积分" width="100">
          <template #default="{ row }">
            <span :class="{ muted: !row.creditsConsumed }">{{ row.creditsConsumed ?? 0 }}</span>
          </template>
        </el-table-column>
        <el-table-column label="创建时间" width="170">
          <template #default="{ row }">{{ formatTime(row.createdAt) }}</template>
        </el-table-column>
        <el-table-column label="操作" width="220" fixed="right">
          <template #default="{ row }">
            <el-button size="small" @click="$router.push(`/dramas/${row.id}`)">详情</el-button>
            <el-button
              v-if="row.status === 'CREATED'"
              size="small"
              type="primary"
              :loading="row._starting"
              @click="start(row)"
            >
              开始生产
            </el-button>
            <el-button v-else-if="canRetry(row)" size="small" type="warning" @click="retry(row)">
              重试
            </el-button>
            <el-button size="small" type="danger" plain :icon="Delete" @click="remove(row)" />
          </template>
        </el-table-column>
        <template #empty>
          <div class="empty-note">
            还没有剧集项目。点右上角「新建剧集」，输入题材后一键启动 11 道工序生产。
          </div>
        </template>
      </el-table>
    </el-card>

    <!-- 新建弹窗 -->
    <el-dialog v-model="dialog" title="新建剧集项目" width="480px">
      <el-form ref="formRef" :model="form" :rules="formRules" label-width="90px">
        <el-form-item label="剧名" prop="title">
          <el-input v-model="form.title" placeholder="例如：都市逆袭第一天" />
        </el-form-item>
        <el-form-item label="题材" prop="theme">
          <el-select v-model="form.theme" placeholder="选择题材" style="width: 100%" allow-create filterable>
            <el-option v-for="t in themes" :key="t" :label="t" :value="t" />
          </el-select>
        </el-form-item>
        <el-form-item label="风格" prop="style">
          <el-select v-model="form.style" style="width: 100%">
            <el-option v-for="s in styles" :key="s" :label="s" :value="s" />
          </el-select>
        </el-form-item>
        <el-form-item label="集数">
          <el-input-number v-model="form.episodeCount" :min="1" :max="100" />
        </el-form-item>
        <el-form-item label="每集场数">
          <el-input-number v-model="form.scenesPerEpisode" :min="1" :max="20" />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="dialog = false">取消</el-button>
        <el-button type="primary" :loading="creating" @click="create">创建并进入详情</el-button>
      </template>
    </el-dialog>
  </div>
</template>

<script setup>
import { ref, reactive, onMounted } from 'vue'
import { useRouter } from 'vue-router'
import { ElMessage, ElMessageBox } from 'element-plus'
import { Plus, Refresh, Delete } from '@element-plus/icons-vue'
import { dramaApi } from '@/api/drama'
import PageHeader from '@/components/PageHeader.vue'
import {
  PROJECT_STATUS_LABELS,
  PROJECT_STATUS_TAG,
  STAGE_LABELS,
} from '@/utils/constants'
import { formatTime } from '@/utils/format'

const router = useRouter()
const list = ref([])
const loading = ref(false)
const dialog = ref(false)
const creating = ref(false)
const formRef = ref()

const themes = ['都市逆袭', '甜宠', '悬疑', '古装宫斗', '战神归来', '重生复仇', '脑洞搞笑', '家庭伦理']
const styles = ['写实', '动漫', '古风', '3D 渲染']

const form = reactive({
  title: '',
  theme: '都市逆袭',
  style: '写实',
  episodeCount: 1,
  scenesPerEpisode: 3,
})

const formRules = {
  title: [{ required: true, message: '请输入剧名', trigger: 'blur' }],
  theme: [{ required: true, message: '请选择题材', trigger: 'change' }],
}

function canRetry(row) {
  return ['FAILED', 'SUSPENDED', 'CANCELLED'].includes(row.status)
}

async function load() {
  loading.value = true
  try {
    list.value = (await dramaApi.list()) || []
  } finally {
    loading.value = false
  }
}

async function create() {
  await formRef.value?.validate().catch(() => Promise.reject())
  creating.value = true
  try {
    const p = await dramaApi.create({ ...form })
    ElMessage.success('已创建')
    dialog.value = false
    router.push(`/dramas/${p.id}`)
  } catch {
    /* http 层已提示 */
  } finally {
    creating.value = false
  }
}

async function start(row) {
  row._starting = true
  try {
    await dramaApi.start(row.id)
    ElMessage.success('已启动，正在按 11 道工序推进')
    router.push(`/dramas/${row.id}`)
  } catch {
    /* http 层已提示 */
  } finally {
    row._starting = false
  }
}

async function retry(row) {
  try {
    await dramaApi.retry(row.id)
    ElMessage.success('已重试')
    router.push(`/dramas/${row.id}`)
  } catch {
    /* http 层已提示 */
  }
}

function remove(row) {
  ElMessageBox.confirm(`确定删除「${row.title}」？该操作不可恢复。`, '删除确认', { type: 'warning' })
    .then(async () => {
      await dramaApi.remove(row.id)
      ElMessage.success('已删除')
      load()
    })
    .catch(() => {})
}

onMounted(load)
</script>
