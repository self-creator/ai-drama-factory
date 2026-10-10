<template>
  <div class="page">
    <PageHeader title="小说直通" subtitle="粘贴一章或几章小说 → AI 编剧拆解事件与分镜 → 引擎自校验 → 你确认后进入下游制作" />

    <!-- ① 输入 -->
    <el-card shadow="never" class="mb">
      <template #header><b>① 输入小说</b></template>
      <el-input v-model="title" placeholder="作品标题（可空，AI 会自拟）" maxlength="100" class="mb8" />
      <el-input
        v-model="novelText"
        type="textarea"
        :rows="12"
        placeholder="粘贴小说正文（一章或几章，最多 20 万字）…"
      />
      <div class="actions">
        <el-button type="primary" :loading="creating" :disabled="!novelText.trim()" @click="onCreate">
          开始编剧与分镜拆分
        </el-button>
        <span v-if="task && ['PENDING','RUNNING','CHECKING'].includes(task.status)" class="hint">
          {{ statusText }}（分钟级任务，自动刷新中…）
        </span>
      </div>
    </el-card>

    <!-- ② 自校验清单 -->
    <el-card v-if="detail" shadow="never" class="mb">
      <template #header>
        <b>② 自校验检查清单</b>
        <el-tag :type="checkTagType" class="ml8">{{ detail.checkOverall || '进行中' }}</el-tag>
        <span class="hint ml8">由 prodline 流程引擎门禁核验（结构/锚点/视觉依据/事件溯源）</span>
      </template>

      <template v-if="detail.check && detail.check.storyboard">
        <div class="check-line">
          分镜门禁：<el-tag :type="detail.check.storyboardStatus === 'PASS' ? 'success' : 'danger'" size="small">
            {{ detail.check.storyboardStatus }}</el-tag>
          <span class="hint ml8">共 {{ detail.check.storyboard.shots }} 镜 / {{ detail.check.storyboard.chars }} 个角色锚点</span>
        </div>
        <div class="check-line">
          事件图谱门禁：<el-tag :type="detail.check.eventsStatus === 'PASS' ? 'success' : 'danger'" size="small">
            {{ detail.check.eventsStatus || '—' }}</el-tag>
          <span v-if="detail.check.events" class="hint ml8">{{ detail.check.events.events }} 个事件</span>
        </div>
        <el-alert
          v-if="detail.check.storyboard && detail.check.storyboard.errors"
          type="error" :closable="false" class="mb8"
          :title="`分镜未过门禁（${detail.check.storyboard.errors.length} 项）`">
          <div v-for="(e, i) in detail.check.storyboard.errors" :key="i">· {{ e }}</div>
        </el-alert>
        <el-alert v-if="detail.errorMsg" type="error" :closable="false" :title="detail.errorMsg" class="mb8" />
      </template>

      <!-- 分镜表预览 -->
      <el-table v-if="shots.length" :data="pagedShots" size="small" border class="mb8">
        <el-table-column prop="id" label="#" width="52" />
        <el-table-column prop="shot_id" label="镜号" width="80" />
        <el-table-column prop="visual" label="画面" min-width="260" show-overflow-tooltip />
        <el-table-column label="台词" min-width="180">
          <template #default="{ row }">
            <span v-if="(row.lines || []).length">{{ (row.lines || []).join(' / ') }}</span>
            <el-tag v-else size="small" type="info">无台词镜</el-tag>
          </template>
        </el-table-column>
        <el-table-column prop="frames" label="帧数" width="70" />
        <el-table-column prop="events" label="事件" width="110">
          <template #default="{ row }">{{ (row.events || []).join(',') }}</template>
        </el-table-column>
      </el-table>
      <el-pagination
        v-if="shots.length > pageSize" layout="prev, pager, next" :page-size="pageSize"
        :total="shots.length" v-model:current-page="page" class="mb8" />

      <!-- ③ 确认 -->
      <div class="actions" v-if="detail.status === 'DONE'">
        <el-button v-if="detail.checkOverall === 'PASS'" type="success" :loading="confirming" @click="onConfirm">
          确认无误，进入下游制作
        </el-button>
        <el-button v-else type="warning" disabled>自校验未通过，确认已被拦截（修分镜后重提）</el-button>
      </div>

      <!-- ④ 一道门确认结果 -->
      <div class="actions" v-if="detail.status === 'CONFIRMED'">
        <el-button type="primary" :loading="asseting" @click="onGenAssets">
          下一步：自动出角色卡与场景图
        </el-button>
        <span class="hint">出完会生成素材验收清单，确认后才开跑成片</span>
      </div>
      <el-alert v-if="detail.status === 'CONFIRMED' && confirmResult" type="success" :closable="false"
        :title="'分镜已落盘：' + confirmResult.projectDir" class="mb8" />

      <!-- ⑤ 素材验收清单（二道门） -->
      <template v-if="detail.status === 'ASSETS_DONE' || (detail.assets && ['ASSETS_DONE','PRODUCTION_RUNNING','PRODUCTION_DONE','PRODUCTION_FAILED'].includes(detail.status))">
        <div class="check-line mb8">
          <b>素材验收清单</b>
          <el-tag :type="detail.assets?.overall === 'PASS' ? 'success' : 'danger'" size="small" class="ml8">
            {{ detail.assets?.overall || '—' }}</el-tag>
          <span class="hint ml8">逐张核对：角色定妆卡 / 场景图（ComfyUI Qwen-Image）</span>
        </div>
        <el-row :gutter="12" class="mb8">
          <el-col v-for="a in allAssets" :key="a.file" :span="4">
            <el-card shadow="hover" body-style="padding:6px">
              <el-image :src="assetSrc(a.file)" fit="cover" style="width:100%;height:150px"
                :preview-src-list="[assetSrc(a.file)]" preview-teleported />
              <div class="asset-name">
                <el-tag size="small" :type="a.type === 'char' ? 'primary' : 'warning'">{{ a.type === 'char' ? '角色' : '场景' }}</el-tag>
                {{ a.name }}
                <el-tag v-if="a.source === 'user-upload'" size="small" type="success">已替换</el-tag>
              </div>
              <el-upload :show-file-list="false" accept="image/png,image/jpeg"
                :before-upload="(f) => onUploadAsset(a, f) || false">
                <el-button size="small" text type="primary" :loading="uploadingFile === a.file">不满意？上传替换</el-button>
              </el-upload>
            </el-card>
          </el-col>
        </el-row>
        <div class="actions" v-if="detail.status === 'ASSETS_DONE'">
          <el-button v-if="detail.assets?.overall === 'PASS'" type="success" :loading="producing" @click="onProduce">
            确认素材，代填配置直接出片
          </el-button>
          <el-button v-else type="warning" disabled>素材自校验未过（有缺图），请重试生成</el-button>
        </div>
      </template>
      <el-alert v-if="detail.status === 'ASSETS_RUNNING'" type="info" :closable="false"
        title="角色卡/场景图生成中（ComfyUI，逐张 1~3 分钟）…" class="mb8" />
      <el-alert v-if="detail.status === 'PRODUCTION_RUNNING'" type="success" :closable="false"
        :title="'分镜成片生产中：profile 已代填 ' + (detail.profilePath || '') + '，台账见 ' + runWatch" class="mb8" />
    </el-card>

    <!-- 历史 -->
    <el-card shadow="never">
      <template #header><b>历史任务</b></template>
      <el-table :data="history" size="small" @row-click="openHistory">
        <el-table-column prop="id" label="#" width="60" />
        <el-table-column prop="title" label="标题" min-width="140" />
        <el-table-column prop="status" label="状态" width="110" />
        <el-table-column prop="checkOverall" label="自校验" width="90" />
        <el-table-column prop="summary" label="摘要" min-width="240" show-overflow-tooltip />
      </el-table>
    </el-card>
  </div>
</template>

<script setup>
import { computed, onBeforeUnmount, onMounted, ref } from 'vue'
import { novelDirectApi } from '@/api/novelDirect'
import PageHeader from '@/components/PageHeader.vue'
import { ElMessage } from 'element-plus'

const title = ref('')
const novelText = ref('')
const creating = ref(false)
const confirming = ref(false)
const task = ref(null)
const detail = ref(null)
const confirmResult = ref(null)
const history = ref([])
const page = ref(1)
const pageSize = 8
let timer = null

const statusText = computed(() => ({
  PENDING: '排队中', RUNNING: 'AI 编剧与分镜拆分中', CHECKING: 'prodline 引擎自校验中',
  ASSETS_RUNNING: '角色卡/场景图生成中', PRODUCTION_RUNNING: '分镜成片生产中',
}[task.value?.status] || ''))

const allAssets = computed(() => [
  ...((detail.value?.assets?.cards) || []),
  ...((detail.value?.assets?.scenes) || []),
])
const runWatch = computed(() => 'D:/project/code/prodline-java/runs')

function assetSrc(f) {
  // 后端文件路径 → 静态预览：走后端文件流（drama-server 静态映射 /assets-preview/**）
  return '/api/novel-direct/file?path=' + encodeURIComponent(f)
}

const shots = computed(() => detail.value?.storyboard?.shots || [])
const pagedShots = computed(() => shots.value.slice((page.value - 1) * pageSize, page.value * pageSize))
const checkTagType = computed(() => (detail.value?.checkOverall === 'PASS' ? 'success' : 'danger'))

async function onCreate() {
  creating.value = true
  try {
    const { id } = await novelDirectApi.create({ title: title.value, novelText: novelText.value })
    ElMessage.success('已提交，开始适配')
    task.value = { id, status: 'PENDING' }
    detail.value = null
    confirmResult.value = null
    await poll(id)
  } finally {
    creating.value = false
  }
}

async function poll(id) {
  stopTimer()
  timer = setInterval(async () => {
    const d = await novelDirectApi.detail(id)
    detail.value = d
    task.value = d
    page.value = 1
    if (!['PENDING', 'RUNNING', 'CHECKING'].includes(d.status)) stopTimer()
  }, 4000)
}

function stopTimer() {
  if (timer) { clearInterval(timer); timer = null }
}

async function onConfirm() {
  confirming.value = true
  try {
    confirmResult.value = await novelDirectApi.confirm(task.value.id)
    ElMessage.success('分镜已确认落盘，可进入素材生成')
    await loadHistory()
    const d = await novelDirectApi.detail(task.value.id)
    detail.value = d; task.value = d
  } finally {
    confirming.value = false
  }
}

const asseting = ref(false)
const producing = ref(false)

async function onGenAssets() {
  asseting.value = true
  try {
    await novelDirectApi.generateAssets(task.value.id)
    ElMessage.success('素材生成已启动')
    poll(task.value.id)   // 轮询覆盖 ASSETS_RUNNING → ASSETS_DONE
  } finally {
    asseting.value = false
  }
}

async function onProduce() {
  producing.value = true
  try {
    const r = await novelDirectApi.produce(task.value.id)
    ElMessage.success('出片已启动（profile 代填完成，doctor 已过）')
    const d = await novelDirectApi.detail(task.value.id)
    detail.value = d; task.value = d
  } finally {
    producing.value = false
  }
}

const uploadingFile = ref('')

/** before-upload：返回 false 阻止 el-upload 默认上传，改走自定义接口。 */
function onUploadAsset(asset, file) {
  uploadingFile.value = asset.file
  novelDirectApi.upload(task.value.id || detail.value.id, asset.file, file)
    .then((d) => {
      detail.value = d; task.value = d
      ElMessage.success('已替换：' + asset.name + '（原图留了 .bak 备份）')
    })
    .finally(() => { uploadingFile.value = '' })
  return false
}

async function openHistory(row) {
  const d = await novelDirectApi.detail(row.id)
  detail.value = d
  task.value = d
  confirmResult.value = null
}

async function loadHistory() {
  history.value = await novelDirectApi.list()
}

onMounted(() => { loadHistory() })
onBeforeUnmount(() => stopTimer())
</script>

<style scoped>
.mb { margin-bottom: 16px; }
.mb8 { margin-bottom: 8px; }
.ml8 { margin-left: 8px; }
.actions { margin-top: 12px; display: flex; align-items: center; gap: 12px; }
.hint { color: var(--el-text-color-secondary); font-size: 12px; }
.check-line { line-height: 1.9; }
.next-steps { text-align: left; font-size: 13px; }
</style>
