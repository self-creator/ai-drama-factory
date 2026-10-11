<template>
  <div class="page">
    <PageHeader title="历史任务" subtitle="所有「小说直通」任务的完整台账，点进任一任务查看产出资产明细或继续处理" />

    <el-card shadow="never">
      <el-table :data="history" size="small" v-loading="loading" @row-click="openAssets">
        <el-table-column prop="id" label="#" width="60" />
        <el-table-column prop="title" label="标题" min-width="140" show-overflow-tooltip />
        <el-table-column prop="status" label="状态" width="160">
          <template #default="{ row }">
            <el-tag size="small" :type="statusType(row.status)" :effect="isRunning(row.status) ? 'dark' : 'light'">
              {{ isRunning(row.status) ? '⟳ ' : '' }}{{ statusTextOf(row.status) }}
            </el-tag>
          </template>
        </el-table-column>
        <el-table-column prop="checkOverall" label="自校验" width="90" />
        <el-table-column prop="summary" label="摘要" min-width="200" show-overflow-tooltip />
        <el-table-column prop="updatedAt" label="最后更新" width="170">
          <template #default="{ row }">{{ fmtTime(row.updatedAt) }}</template>
        </el-table-column>
        <el-table-column prop="createdAt" label="创建时间" width="170">
          <template #default="{ row }">{{ fmtTime(row.createdAt) }}</template>
        </el-table-column>
        <el-table-column label="操作" width="200" fixed="right">
          <template #default="{ row }">
            <el-button size="small" text type="success" @click.stop="openAssets(row)">资产明细</el-button>
            <el-button size="small" text type="primary" @click.stop="openFlow(row)">查看流程</el-button>
            <el-button size="small" text type="danger" @click.stop="onDeleteHistory(row)">删除</el-button>
          </template>
        </el-table-column>
        <template #empty>
          <span class="hint">暂无历史任务，去「生成编剧」页新建一个吧</span>
        </template>
      </el-table>
      <el-pagination v-if="historyTotal > 0" class="mt8" background
        layout="total, sizes, prev, pager, next, jumper" :total="historyTotal"
        :page-sizes="[10, 20, 50, 100]" :page-size="historyPage.size"
        v-model:current-page="historyPage.page" @current-change="loadHistory"
        @size-change="onHistorySizeChange" />
    </el-card>
  </div>
</template>

<script setup>
import { onMounted, ref } from 'vue'
import { useRouter } from 'vue-router'
import { ElMessage, ElMessageBox } from 'element-plus'
import { novelDirectApi } from '@/api/novelDirect'
import PageHeader from '@/components/PageHeader.vue'
import { isRunning, statusTextOf, statusType, fmtTime } from '@/utils/novelDirectStatus'

const router = useRouter()
const history = ref([])
const historyTotal = ref(0)
const historyPage = ref({ page: 1, size: 20 })
const loading = ref(false)

/** 取历史任务列表（可传页码；不传则用当前页）。 */
async function loadHistory(p) {
  if (typeof p === 'number') historyPage.value.page = p
  loading.value = true
  try {
    const r = await novelDirectApi.list(historyPage.value.page, historyPage.value.size)
    history.value = r.items || []
    historyTotal.value = r.total || 0
    // 页码越界（比如删光了最后一页）自动退回最后一页
    if (history.value.length === 0 && historyPage.value.page > 1) {
      historyPage.value.page = Math.max(1, Math.ceil(historyTotal.value / historyPage.value.size) || 1)
      const r2 = await novelDirectApi.list(historyPage.value.page, historyPage.value.size)
      history.value = r2.items || []
    }
  } catch (e) {
    ElMessage.error(e?.response?.data?.message || e.message || '历史任务加载失败')
  } finally {
    loading.value = false
  }
}

function onHistorySizeChange(size) {
  historyPage.value.size = size
  historyPage.value.page = 1
  loadHistory()
}

/** 查看流程：跳到生成编剧页并载入该任务。 */
function openFlow(row) {
  router.push({ name: 'novel-direct', query: { id: row.id } })
}

/** 资产明细：跳到资产明细页并选中该任务。 */
function openAssets(row) {
  router.push({ name: 'novel-assets', query: { id: row.id } })
}

/** 删除一条历史任务。进行中的要二次确认并带 force=true；磁盘目录一律保留。 */
async function onDeleteHistory(row) {
  const running = isRunning(row.status)
  const name = row.title || ('#' + row.id)
  try {
    await ElMessageBox.confirm(
      running
        ? `《${name}》正在「${statusTextOf(row.status)}」，删除会打断后台执行。确定强制删除？`
        : `确定删除《${name}》？只删除这条记录，已落盘的素材/成片目录会保留。`,
      running ? '强制删除' : '删除确认',
      { type: 'warning', confirmButtonText: '删除', cancelButtonText: '取消', confirmButtonClass: 'el-button--danger' },
    )
  } catch {
    return // 用户取消
  }
  try {
    const r = await novelDirectApi.remove(row.id, running)
    ElMessage.success('已删除任务 #' + row.id + (r?.projectDir ? `（磁盘目录保留：${r.projectDir}）` : ''))
    await loadHistory()
  } catch (e) {
    ElMessage.error(e?.response?.data?.message || e.message || '删除失败')
  }
}

onMounted(() => loadHistory())
</script>

<style scoped>
.hint { color: var(--el-text-color-secondary); font-size: 12px; }
.mt8 { margin-top: 8px; }
</style>
