<template>
  <div class="page" v-loading="loading">
    <PageHeader title="市场看盘" subtitle="各平台畅销榜 → 题材/发行时间/获利窗口分析 + 自有发行正反馈">
      <template #actions>
        <el-button :icon="Refresh" @click="load">刷新</el-button>
        <el-button :icon="Download" :loading="collecting" @click="doCollect">触发采集</el-button>
      </template>
    </PageHeader>

    <!-- 数据源状态 -->
    <el-card shadow="never" class="card-gap">
      <template #header>
        <div class="card-header">
          <span>数据源</span>
          <el-tag v-if="sources?.jobActive" type="success" size="small">每日 06:30 采集任务已激活</el-tag>
          <el-tag v-else type="info" size="small">采集任务未激活</el-tag>
        </div>
      </template>
      <div class="source-row">
        <span class="muted">已加载 provider：</span>
        <el-tag v-for="p in sources?.providers || []" :key="p" size="small" style="margin-right: 6px">{{ p }}</el-tag>
        <span v-if="!(sources?.providers || []).length" class="muted">无</span>
      </div>
      <el-alert v-if="sources?.empty" type="warning" :closable="false" show-icon style="margin-top: 8px">
        {{ sources.empty }}
      </el-alert>
    </el-card>

    <el-tabs v-model="tab">
      <!-- 热榜 -->
      <el-tab-pane label="平台热榜" name="rankings">
        <el-card shadow="never">
          <el-form :inline="true" style="margin-bottom: 8px">
            <el-form-item label="平台">
              <el-select v-model="filter.platform" clearable placeholder="全部" style="width: 140px" @change="loadRankings">
                <el-option v-for="p in platformOptions" :key="p" :label="p" :value="p" />
              </el-select>
            </el-form-item>
            <el-form-item label="题材">
              <el-select v-model="filter.genre" clearable placeholder="全部" style="width: 140px" @change="loadRankings">
                <el-option v-for="g in genres" :key="g" :label="g" :value="g" />
              </el-select>
            </el-form-item>
          </el-form>

          <el-alert v-if="!rankings.hasData" type="info" :closable="false" show-icon>
            {{ rankings.empty || '暂无热榜数据' }}
          </el-alert>
          <el-table v-else :data="rankings.items" size="small" stripe max-height="560">
            <el-table-column prop="rank" label="排名" width="70" />
            <el-table-column prop="title" label="剧名" min-width="180" />
            <el-table-column prop="platform" label="平台" width="120" />
            <el-table-column prop="genre" label="题材" width="110" />
            <el-table-column prop="releaseDate" label="发行日期" width="120" />
            <el-table-column label="热度" width="110">
              <template #default="{ row }">{{ row.heat?.toFixed?.(0) ?? row.heat }}</template>
            </el-table-column>
            <el-table-column label="预估收入" width="120">
              <template #default="{ row }">¥{{ centsToYuan(row.revenueCents) }}</template>
            </el-table-column>
            <el-table-column prop="episodeCount" label="集数" width="70" />
          </el-table>
        </el-card>

        <!-- 题材聚合 -->
        <el-card shadow="never" class="card-gap" style="margin-top: 16px">
          <template #header>题材聚合（按平均热度排序）</template>
          <el-table :data="genresData" size="small" stripe>
            <el-table-column prop="genre" label="题材" width="140" />
            <el-table-column prop="titles" label="上榜剧数" width="110" />
            <el-table-column label="平均热度" width="120">
              <template #default="{ row }">{{ row.avgHeat?.toFixed?.(0) ?? row.avgHeat }}</template>
            </el-table-column>
            <el-table-column label="平均排名" width="110">
              <template #default="{ row }">{{ row.avgRank?.toFixed?.(1) ?? row.avgRank }}</template>
            </el-table-column>
            <el-table-column label="合计收入" width="130">
              <template #default="{ row }">¥{{ centsToYuan(row.revenueCents) }}</template>
            </el-table-column>
            <template #empty><div class="empty-note">暂无题材数据</div></template>
          </el-table>
        </el-card>
      </el-tab-pane>

      <!-- 自有观察（正反馈层） -->
      <el-tab-pane label="自有发行观察" name="own">
        <el-card shadow="never" class="card-gap">
          <template #header>
            <div class="card-header">
              <span>ROI 概览</span>
              <el-button size="small" type="primary" @click="openObserve">记录观察</el-button>
            </div>
          </template>
          <el-alert v-if="!roi.hasData" type="info" :closable="false" show-icon>
            {{ roi.empty || '暂无观察记录' }}
          </el-alert>
          <el-row v-else :gutter="16">
            <el-col :span="6">
              <div class="roi-item">
                <div class="mini-label">样本数</div>
                <div class="mini-value">{{ roi.samples }}</div>
              </div>
            </el-col>
            <el-col :span="6">
              <div class="roi-item">
                <div class="mini-label">总营收</div>
                <div class="mini-value">¥{{ centsToYuan(roi.totalRevenueCents) }}</div>
              </div>
            </el-col>
            <el-col :span="6">
              <div class="roi-item">
                <div class="mini-label">总成本</div>
                <div class="mini-value">
                  {{ roi.totalCostCents == null ? '未填成本' : `¥${centsToYuan(roi.totalCostCents)}` }}
                </div>
              </div>
            </el-col>
            <el-col :span="6">
              <div class="roi-item">
                <div class="mini-label">ROI</div>
                <div class="mini-value" :class="roiColor">
                  {{ roi.roi == null ? '不适用' : roi.roi.toFixed(2) }}
                </div>
              </div>
            </el-col>
          </el-row>
        </el-card>

        <el-card shadow="never">
          <el-table :data="ownList" size="small" stripe>
            <el-table-column label="所属剧目" min-width="170">
              <template #default="{ row }">{{ projectTitle(row.projectId) }}</template>
            </el-table-column>
            <el-table-column prop="observeDate" label="观察日期" width="115" />
            <el-table-column prop="platform" label="平台" width="100" />
            <el-table-column prop="genre" label="题材" width="110" />
            <el-table-column label="播放" width="90">
              <template #default="{ row }">{{ row.views ?? '—' }}</template>
            </el-table-column>
            <el-table-column label="完播率" width="90">
              <template #default="{ row }">
                {{ row.completionRate == null ? '—' : `${(row.completionRate * 100).toFixed(0)}%` }}
              </template>
            </el-table-column>
            <el-table-column label="营收" width="110">
              <template #default="{ row }">{{ row.revenueCents == null ? '—' : `¥${centsToYuan(row.revenueCents)}` }}</template>
            </el-table-column>
            <el-table-column label="成本" width="110">
              <template #default="{ row }">{{ row.costCents == null ? '—' : `¥${centsToYuan(row.costCents)}` }}</template>
            </el-table-column>
            <el-table-column label="ROI" width="90">
              <template #default="{ row }">
                <span v-if="row.roi == null" class="muted">不适用</span>
                <span v-else :class="row.roi >= 1 ? 'roi-good' : 'roi-bad'">{{ row.roi.toFixed(2) }}</span>
              </template>
            </el-table-column>
            <el-table-column label="操作" width="90">
              <template #default="{ row }">
                <el-button size="small" type="danger" plain @click="removeObserve(row)">删除</el-button>
              </template>
            </el-table-column>
            <template #empty><div class="empty-note">暂无观察记录</div></template>
          </el-table>
        </el-card>
      </el-tab-pane>
    </el-tabs>

    <!-- 记录观察 -->
    <el-dialog v-model="dialog" title="记录自有发行观察" width="520px">
      <el-form ref="formRef" :model="form" :rules="obRules" label-width="110px">
        <el-form-item label="所属剧目" prop="projectId">
          <el-select v-model="form.projectId" filterable placeholder="选择要观察的自有剧目" style="width: 100%">
            <el-option
              v-for="p in projects"
              :key="p.id"
              :label="`${p.title}（${p.status || '—'}）`"
              :value="p.id"
            />
          </el-select>
          <div class="muted" style="font-size: 12px">
            观察必须挂在真实剧目上，后端据此做 ROI 与题材正反馈分析
          </div>
        </el-form-item>
        <el-form-item label="平台" prop="platform">
          <el-input v-model="form.platform" placeholder="如 douyin" />
        </el-form-item>
        <el-form-item label="题材">
          <el-select v-model="form.genre" clearable filterable allow-create placeholder="可选" style="width: 100%">
            <el-option v-for="g in genres" :key="g" :label="g" :value="g" />
          </el-select>
        </el-form-item>
        <el-form-item label="观察日期">
          <el-date-picker v-model="form.observeDate" type="date" value-format="YYYY-MM-DD" style="width: 100%" />
        </el-form-item>
        <el-form-item label="发布时间">
          <el-date-picker v-model="form.releaseDate" type="date" value-format="YYYY-MM-DD" style="width: 100%" />
        </el-form-item>
        <el-form-item label="播放量">
          <el-input-number v-model="form.views" :min="0" style="width: 100%" />
        </el-form-item>
        <el-form-item label="完播率">
          <el-input-number
            v-model="form.completionRate"
            :min="0" :max="1" :step="0.01" :precision="2"
            style="width: 100%"
          />
          <div class="muted" style="font-size: 12px">0~1 的小数，如 0.35 表示 35%</div>
        </el-form-item>
        <el-form-item label="营收(分)">
          <el-input-number v-model="form.revenueCents" :min="0" style="width: 100%" />
        </el-form-item>
        <el-form-item label="成本(分)">
          <el-input-number v-model="form.costCents" :min="0" style="width: 100%" />
          <div class="muted" style="font-size: 12px">留空则 ROI 显示为 null 而非 0（0 会被误读成刚好回本）</div>
        </el-form-item>
        <el-form-item label="观察窗口">
          <el-input-number v-model="form.windowDays" :min="1" style="width: 100%" />
          <div class="muted" style="font-size: 12px">数据覆盖发布后多少天，默认 1</div>
        </el-form-item>
        <el-form-item label="置信度">
          <el-select v-model="form.confidence" style="width: 100%">
            <el-option label="高" value="HIGH" />
            <el-option label="中" value="MEDIUM" />
            <el-option label="低" value="LOW" />
          </el-select>
        </el-form-item>
        <el-form-item label="备注">
          <el-input v-model="form.notes" type="textarea" :rows="2" placeholder="可选" />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="dialog = false">取消</el-button>
        <el-button type="primary" :loading="submitting" @click="submitObserve">保存</el-button>
      </template>
    </el-dialog>
  </div>
</template>

<script setup>
import { ref, reactive, computed, onMounted } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { Refresh, Download } from '@element-plus/icons-vue'
import { marketApi } from '@/api/market'
import { dramaApi } from '@/api/drama'
import PageHeader from '@/components/PageHeader.vue'
import { centsToYuan } from '@/utils/format'

const loading = ref(false)
const tab = ref('rankings')
const sources = ref(null)
const rankings = ref({ hasData: false, items: [] })
const genresData = ref([])
const ownList = ref([])
const projects = ref([])
const roi = ref({ hasData: false })
const collecting = ref(false)
const dialog = ref(false)
const submitting = ref(false)
const formRef = ref()

const filter = reactive({ platform: '', genre: '' })
const form = reactive({
  projectId: '',
  platform: 'douyin',
  genre: '',
  observeDate: '',
  releaseDate: '',
  views: 0,
  completionRate: 0,
  revenueCents: 0,
  costCents: 0,
  windowDays: 1,
  confidence: 'MEDIUM',
  notes: '',
})

const obRules = {
  projectId: [{ required: true, message: '请选择所属剧目', trigger: 'change' }],
  platform: [{ required: true, message: '请输入平台', trigger: 'blur' }],
}

/** projectId → 剧目标题；观察记录表里只存 id，要显示成人看得懂的名字。 */
function projectTitle(id) {
  if (!id) return '—'
  return projects.value.find((p) => p.id === id)?.title || id
}

const platformOptions = computed(() => {
  const set = new Set(rankings.value.items?.map((i) => i.platform).filter(Boolean))
  return [...set]
})
const genres = computed(() => genresData.value.map((g) => g.genre).filter(Boolean))
const roiColor = computed(() => {
  if (roi.value.roi == null) return ''
  return roi.value.roi >= 1 ? 'roi-good' : 'roi-bad'
})

async function load() {
  loading.value = true
  try {
    await Promise.all([loadSources(), loadRankings(), loadGenres(), loadProjects(), loadOwn(), loadRoi()])
  } finally {
    loading.value = false
  }
}

const loadSources = () => marketApi.sources().then((d) => (sources.value = d)).catch(() => {})
const loadGenres = () =>
  marketApi.genres().then((d) => (genresData.value = d?.genres || [])).catch(() => {})
const loadProjects = () =>
  dramaApi.list().then((d) => (projects.value = Array.isArray(d) ? d : d?.items || [])).catch(() => {})
const loadOwn = () =>
  marketApi.ownList().then((d) => (ownList.value = Array.isArray(d) ? d : d?.items || [])).catch(() => {})
const loadRoi = () => marketApi.ownRoi().then((d) => (roi.value = d || { hasData: false })).catch(() => {})

function loadRankings() {
  return marketApi
    .rankings({ ...filter })
    .then((d) => (rankings.value = d || { hasData: false, items: [] }))
    .catch(() => {})
}

async function doCollect() {
  collecting.value = true
  try {
    const d = await marketApi.collect({})
    ElMessage.success(d?.message || '采集已触发')
  } finally {
    collecting.value = false
  }
}

function openObserve() {
  dialog.value = true
  form.projectId = projects.value[0]?.id || ''
  form.platform = 'douyin'
  form.genre = ''
  form.observeDate = new Date().toISOString().slice(0, 10)
  form.releaseDate = ''
  form.views = 0
  form.completionRate = 0
  form.revenueCents = 0
  form.costCents = 0
  form.windowDays = 1
  form.confidence = 'MEDIUM'
  form.notes = ''
}

async function submitObserve() {
  await formRef.value?.validate().catch(() => Promise.reject())
  submitting.value = true
  try {
    await marketApi.ownCreate({ ...form })
    ElMessage.success('已记录')
    dialog.value = false
    await Promise.all([loadOwn(), loadRoi()])
  } finally {
    submitting.value = false
  }
}

function removeObserve(row) {
  ElMessageBox.confirm('确定删除该观察记录？', '确认', { type: 'warning' })
    .then(async () => {
      await marketApi.ownRemove(row.id)
      ElMessage.success('已删除')
      await Promise.all([loadOwn(), loadRoi()])
    })
    .catch(() => {})
}

onMounted(load)
</script>

<style scoped>
.card-header {
  display: flex;
  align-items: center;
  justify-content: space-between;
}
.source-row {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 4px;
}
.mini-label {
  font-size: 12px;
  color: #909399;
}
.mini-value {
  font-size: 22px;
  font-weight: 600;
  margin-top: 4px;
}
.roi-good {
  color: #67c23a;
}
.roi-bad {
  color: #f56c6c;
}
</style>
