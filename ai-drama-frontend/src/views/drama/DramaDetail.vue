<template>
  <div class="page" v-loading="loading">
    <PageHeader :title="project?.title || '剧目详情'" :subtitle="subtitleText">
      <template #actions>
        <el-button :icon="Back" @click="$router.push('/dramas')">返回列表</el-button>
        <el-button :icon="Refresh" @click="reload">刷新</el-button>
        <el-button
          v-if="project?.status === 'CREATED'"
          type="primary"
          :icon="VideoPlay"
          @click="start"
        >
          开始生产
        </el-button>
        <el-dropdown v-if="canRetry" @command="onRetry">
          <el-button type="warning">
            从阶段重试<el-icon><ArrowDown /></el-icon>
          </el-button>
          <template #dropdown>
            <el-dropdown-menu>
              <el-dropdown-item
                v-for="s in STAGES"
                :key="s.key"
                :command="s.key"
              >
                从「{{ s.label }}」重试
              </el-dropdown-item>
            </el-dropdown-menu>
          </template>
        </el-dropdown>
        <!-- 成片下载：只在真有 filmUri 的集上出现，没有就不给假按钮 -->
        <el-dropdown v-if="filmEpisodes.length" @command="downloadFilm">
          <el-button type="success" :icon="Download">
            下载成片<el-icon><ArrowDown /></el-icon>
          </el-button>
          <template #dropdown>
            <el-dropdown-menu>
              <el-dropdown-item v-for="ep in filmEpisodes" :key="ep.id" :command="ep.id">
                第 {{ ep.episodeNo }} 集<template v-if="ep.filmDurationMs">
                  （{{ formatDuration(ep.filmDurationMs) }}）</template>
              </el-dropdown-item>
            </el-dropdown-menu>
          </template>
        </el-dropdown>
        <el-button :icon="Download" :disabled="!assets.length" @click="downloadPackage">
          导出整包
        </el-button>
      </template>
    </PageHeader>

    <!--
      子资源**取不到**时必须看得见。
      这些请求原先一律 `.catch(() => [])`：页面不会被一个抖动拖垮（这个意图是对的），
      但"没有数据"与"请求失败"在界面上完全一样 —— 后端后来把「项目/集不存在」从
      "静默返回空数组"改成了显式 400，如果前端继续吞掉，那处修复对用户就是不可见的。
      所以：照旧降级渲染，但把失败项列出来。
    -->
    <el-alert
      v-if="degraded.length"
      type="warning"
      :closable="false"
      class="card-gap"
      show-icon
    >
      <template #title>以下数据这次没取到（页面其余部分不受影响）</template>
      <ul class="degraded-list">
        <li v-for="(d, i) in degraded" :key="i">{{ d }}</li>
      </ul>
    </el-alert>

    <!-- 市场参考（生产前调研）：把"剧本生成时会参考哪些市场信息"摆在明面上 -->
    <el-card v-if="marketPref?.available" shadow="never" class="card-gap">
      <template #header>
        <div class="market-head">
          <span>市场参考 · 生产前调研</span>
          <el-tag size="small" :type="marketPref.usedSeed ? 'danger' : 'success'">
            数据日期 {{ marketPref.dataDate }}
          </el-tag>
        </div>
      </template>

      <el-alert
        v-if="marketPref.usedSeed"
        type="error"
        :closable="false"
        show-icon
        style="margin-bottom: 10px"
        title="该参考来自演示种子数据（编造），不可作为创作依据"
      />

      <div class="market-row">
        <span class="market-label">热门题材</span>
        <el-tag
          v-for="g in marketPref.topGenres || []"
          :key="g.genre"
          size="small"
          type="info"
          style="margin-right: 6px"
        >{{ g.genre }} · {{ g.titles }} 部</el-tag>
        <span v-if="!(marketPref.topGenres || []).length" class="muted">暂无</span>
      </div>

      <div class="market-row">
        <span class="market-label">榜首作品</span>
        <span>{{ (marketPref.hotTitles || []).join('、') || '—' }}</span>
      </div>

      <div class="market-note">
        {{ marketPref.disclaimer }}　开始生产时，这段参考会自动带进剧本生成，
        用于把握题材倾向（不会照抄具体作品）。
      </div>
    </el-card>

    <!-- 概览卡片 -->
    <el-row :gutter="16" class="card-gap">
      <el-col :span="6">
        <el-card shadow="never">
          <div class="stat-label">状态</div>
          <div class="stat-value">
            <el-tag :type="PROJECT_STATUS_TAG[project?.status]">
              {{ PROJECT_STATUS_LABELS[project?.status] || project?.status }}
            </el-tag>
          </div>
        </el-card>
      </el-col>
      <el-col :span="6">
        <el-card shadow="never">
          <div class="stat-label">当前工序</div>
          <div class="stat-value">
            {{ STAGE_LABELS[project?.currentStage] || project?.currentStage || '—' }}
          </div>
        </el-card>
      </el-col>
      <el-col :span="6">
        <el-card shadow="never">
          <div class="stat-label">消耗积分</div>
          <div class="stat-value">{{ project?.creditsConsumed ?? 0 }}</div>
        </el-card>
      </el-col>
      <el-col :span="6">
        <el-card shadow="never">
          <div class="stat-label">集数 / 每集场数</div>
          <div class="stat-value">{{ project?.episodeCount }} / {{ project?.scenesPerEpisode }}</div>
        </el-card>
      </el-col>
    </el-row>

    <!-- ★ 排队时间（README §3.4：必须展示给用户） -->
    <el-alert
      v-if="queue && queue.waiting"
      type="info"
      :closable="false"
      class="card-gap"
      show-icon
    >
      <template #title>
        排队中（队列位置 {{ queue.position ?? '—' }}）· 已等待 {{ formatWaiting(queue.waitedMs) }}
        <span v-if="queue.note" class="muted"> — {{ queue.note }}</span>
      </template>
    </el-alert>

    <!-- ★ 11 道工序步骤条（后端不返回 stages，按 STAGES 本地补齐） -->
    <el-card shadow="never" class="card-gap">
      <template #header>
        <span>生产流水线（11 道工序）</span>
      </template>
      <el-steps :active="activeStep" align-center finish-status="success" process-status="process">
        <el-step
          v-for="s in STAGES"
          :key="s.key"
          :title="s.label"
          :status="stageStatus(s.key)"
        >
          <template #icon>
            <el-icon><component :is="s.icon" /></el-icon>
          </template>
        </el-step>
      </el-steps>
      <el-alert
        v-if="project?.status === 'FAILED' && project?.lastError"
        type="error"
        :closable="false"
        style="margin-top: 16px"
        show-icon
      >
        <template #title>最后错误</template>
        {{ project.lastError }}
      </el-alert>
    </el-card>

    <el-tabs v-model="tab">
      <!-- 分集分场 -->
      <el-tab-pane label="分集分场" name="episodes">
        <el-empty v-if="!episodes.length" description="暂无分集：启动生产后由 SCRIPT 阶段产出" />
        <el-collapse v-else v-model="openEpisodes" @change="onCollapseChange">
          <el-collapse-item
            v-for="ep in episodes"
            :key="ep.id"
            :name="ep.id"
          >
            <template #title>
              <span class="ep-title">
                第 {{ ep.episodeNo }} 集 · {{ ep.title || '未命名' }}
                <el-tag v-if="ep.filmUri" size="small" type="success" effect="plain" style="margin-left: 8px">
                  已成片 {{ formatDuration(ep.filmDurationMs) }}
                </el-tag>
              </span>
            </template>
            <div v-loading="ep._loading">
              <div v-if="ep.synopsis" class="muted" style="margin-bottom: 12px">{{ ep.synopsis }}</div>
              <el-table :data="ep._scenes || []" size="small" stripe>
                <el-table-column prop="sceneNo" label="场" width="60" />
                <el-table-column prop="heading" label="场景" min-width="200" />
                <el-table-column label="角色" width="140">
                  <template #default="{ row }">
                    <el-tag v-for="c in row.characters || []" :key="c" size="small" style="margin-right: 4px">
                      {{ c }}
                    </el-tag>
                  </template>
                </el-table-column>
                <el-table-column label="台词" width="90">
                  <template #default="{ row }">{{ (row.dialogues || []).length }} 句</template>
                </el-table-column>
                <el-table-column label="媒体" min-width="240">
                  <template #default="{ row }">
                    <div class="media-cell">
                      <el-tag v-if="row.imageUri" size="small" type="primary" effect="plain">首帧</el-tag>
                      <el-tag v-if="row.videoUri" size="small" type="success" effect="plain">视频</el-tag>
                      <el-tag v-if="row.voiceUri" size="small" type="warning" effect="plain">配音</el-tag>
                      <el-tag v-if="row.bgmUri" size="small" type="info" effect="plain">配乐</el-tag>
                      <span v-if="!row.imageUri && !row.videoUri && !row.voiceUri" class="muted">—</span>
                    </div>
                  </template>
                </el-table-column>
              </el-table>
            </div>
          </el-collapse-item>
        </el-collapse>
      </el-tab-pane>

      <!-- 媒体资产 -->
      <el-tab-pane label="媒体资产" name="assets">
        <el-radio-group v-model="assetFilter" size="small" style="margin-bottom: 12px">
          <el-radio-button label="">全部</el-radio-button>
          <el-radio-button v-for="(label, k) in ASSET_LABELS" :key="k" :label="k">{{ label }}</el-radio-button>
        </el-radio-group>
        <el-table :data="filteredAssets" size="small" stripe>
          <el-table-column label="类型" width="100">
            <template #default="{ row }">
              <el-tag size="small" effect="plain">{{ ASSET_LABELS[row.assetType] || row.assetType }}</el-tag>
            </template>
          </el-table-column>
          <el-table-column label="提供者" width="140">
            <template #default="{ row }">{{ providerLabel(row.providerId) || '—' }}</template>
          </el-table-column>
          <el-table-column label="体积" width="110">
            <template #default="{ row }">
              <!-- 真实产物优先看体积：mock 是 180B/111B，真视频 ~2.9MB -->
              <span :class="{ 'mock-size': row.sizeBytes != null && row.sizeBytes < 1024 }">
                {{ formatBytes(row.sizeBytes) }}
              </span>
            </template>
          </el-table-column>
          <el-table-column label="时长" width="90">
            <template #default="{ row }">{{ row.durationMs ? formatDuration(row.durationMs) : '—' }}</template>
          </el-table-column>
          <el-table-column prop="uri" label="URI" min-width="240" show-overflow-tooltip>
            <template #default="{ row }"><span class="mono">{{ row.uri }}</span></template>
          </el-table-column>
          <el-table-column label="操作" width="90">
            <template #default="{ row }">
              <el-button size="small" @click="downloadAsset(row)">下载</el-button>
            </template>
          </el-table-column>
          <template #empty><div class="empty-note">暂无资产</div></template>
        </el-table>
      </el-tab-pane>

      <!-- 执行日志 -->
      <el-tab-pane label="执行日志" name="logs">
        <el-table :data="logs" size="small" stripe max-height="600">
          <el-table-column label="级别" width="90">
            <template #default="{ row }">
              <el-tag
                size="small"
                :type="row.level === 'ERROR' ? 'danger' : row.level === 'WARN' ? 'warning' : 'info'"
              >
                {{ row.level }}
              </el-tag>
            </template>
          </el-table-column>
          <el-table-column label="工序" width="130">
            <template #default="{ row }">{{ STAGE_LABELS[row.stage] || row.stage }}</template>
          </el-table-column>
          <el-table-column prop="message" label="消息" min-width="360" />
          <el-table-column label="提供者" width="120">
            <template #default="{ row }">{{ providerLabel(row.providerId) || '—' }}</template>
          </el-table-column>
          <el-table-column label="时间" width="170">
            <template #default="{ row }">{{ formatTime(row.createdAt) }}</template>
          </el-table-column>
          <template #empty><div class="empty-note">暂无日志</div></template>
        </el-table>
      </el-tab-pane>

      <!-- 剧本（原始 JSON 友好展示） -->
      <el-tab-pane label="剧本 / 角色" name="script">
        <el-row :gutter="16">
          <el-col :span="12">
            <el-card shadow="never">
              <template #header>剧本结构</template>
              <pre v-if="script" class="json-box">{{ pretty(script) }}</pre>
              <div v-else class="empty-note">暂无剧本（SCRIPT 阶段产出后可见）</div>
            </el-card>
          </el-col>
          <el-col :span="12">
            <el-card shadow="never">
              <template #header>角色设定</template>
              <pre v-if="characters" class="json-box">{{ pretty(characters) }}</pre>
              <div v-else class="empty-note">暂无角色（CHARACTER 阶段产出后可见）</div>
            </el-card>
          </el-col>
        </el-row>
      </el-tab-pane>
      <!-- ★ 人工干预：任意工序换成自己的文本或素材 -->
      <el-tab-pane name="override">
        <template #label>
          <span class="tab-with-badge">
            人工干预
            <el-tag v-if="overrideCount" size="small" type="success" effect="dark" round>
              {{ overrideCount }}
            </el-tag>
          </span>
        </template>
        <StageOverridePanel :project-id="id" @applied="onApplied" @changed="refreshOverrideCount" />
      </el-tab-pane>
    </el-tabs>
  </div>
</template>

<script setup>
import { ref, computed, onMounted, onBeforeUnmount } from 'vue'
import { useRoute } from 'vue-router'
import { ElMessage } from 'element-plus'
import { Refresh, Back, VideoPlay, ArrowDown, Download } from '@element-plus/icons-vue'
import { dramaApi, exportApi } from '@/api/drama'
import { marketApi } from '@/api/market'
import { downloadWithAuth, safeFileName } from '@/utils/download'
import PageHeader from '@/components/PageHeader.vue'
import StageOverridePanel from '@/components/StageOverridePanel.vue'
import {
  STAGES,
  STAGE_LABELS,
  STAGE_ORDER,
  ASSET_LABELS,
  PROJECT_STATUS_LABELS,
  PROJECT_STATUS_TAG,
  providerLabel,
} from '@/utils/constants'
import { formatTime, formatBytes, formatDuration, formatWaiting, parseJsonSafely } from '@/utils/format'

const route = useRoute()
const id = route.params.id

const loading = ref(false)
const project = ref(null)
const episodes = ref([])
/** 本次加载中"取不到"的子资源：降级渲染 + 明确提示，不许静默变空。 */
const degraded = ref([])

/**
 * 子资源降级包装器：记下失败原因并返回兜底值。
 *
 * <p>为什么不直接 `.catch(() => [])`：那样"没有数据"和"请求失败"在界面上无法区分，
 * 后端为这几条接口新加的显式 400 也会被前端吃掉、对用户完全不可见。
 */
function soft(label, fallback) {
  return (e) => {
    const msg = e?.response?.data?.message || e?.response?.data?.error || e?.message || '请求失败'
    degraded.value.push(`${label}：${msg}`)
    return fallback
  }
}
const assets = ref([])
const logs = ref([])
const queue = ref(null)
const tab = ref('episodes')
const assetFilter = ref('')
const openEpisodes = ref([])
/** 生效中的人工产物条数（tab 上的角标）。 */
const overrideCount = ref(0)
/** 当前市场参考（当日榜单摘要）；后端不可用时为 null，卡片自动隐藏。 */
const marketPref = ref(null)
let timer = null

const subtitleText = computed(() => {
  const p = project.value
  if (!p) return ''
  return `${p.theme || ''} · ${p.style || ''} · 创建于 ${formatTime(p.createdAt)}`
})

const canRetry = computed(() =>
  ['FAILED', 'SUSPENDED', 'CANCELLED'].includes(project.value?.status),
)

/** 有 filmUri 的分集——只有它们能下成片。没有成片就不该给按钮。 */
const filmEpisodes = computed(() => episodes.value.filter((e) => e.filmUri))

/** 已完成到第几步（用于 steps 的 active）。 */
const activeStep = computed(() => {
  const p = project.value
  if (!p) return 0
  if (p.status === 'COMPLETED') return STAGES.length
  const last = p.lastCompletedStage
  if (!last) return 0
  return STAGE_ORDER.indexOf(last) + 1
})

/** 单步状态：已完成 / 失败 / 进行中。 */
function stageStatus(key) {
  const p = project.value
  if (!p) return 'wait'
  const idx = STAGE_ORDER.indexOf(key)
  const lastIdx = p.lastCompletedStage ? STAGE_ORDER.indexOf(p.lastCompletedStage) : -1
  if (idx <= lastIdx) return 'success'
  if (p.status === 'FAILED' && p.currentStage === key) return 'error'
  if (p.status === 'RUNNING' && p.currentStage === key) return 'process'
  return 'wait'
}

const filteredAssets = computed(() =>
  assetFilter.value ? assets.value.filter((a) => a.assetType === assetFilter.value) : assets.value,
)

const script = computed(() => parseJsonSafely(project.value?.scriptJson))
const characters = computed(() => parseJsonSafely(project.value?.charactersJson))

function pretty(v) {
  return JSON.stringify(v, null, 2)
}

async function reload() {
  loading.value = true
  degraded.value = []
  try {
    const [p, eps, as, lg, q, ov, mp] = await Promise.all([
      dramaApi.detail(id),
      dramaApi.episodes(id).catch(soft('分集', [])),
      dramaApi.assets(id).catch(soft('媒体资产', [])),
      dramaApi.logs(id).catch(soft('执行日志', [])),
      dramaApi.queue(id).catch(soft('生产队列', null)),
      dramaApi.overrides(id).catch(soft('人工覆盖清单', { items: [] })),
      // 市场参考是**增值信息**：取不到就隐藏卡片，绝不让调研失败拖垮详情页
      marketApi.preference().catch(soft('市场参考', null)),
    ])
    project.value = p
    marketPref.value = mp
    episodes.value = (eps || []).map((e) => ({ ...e, _scenes: null, _loading: false }))
    // assets 可能是数组或 {items:[]}
    assets.value = Array.isArray(as) ? as : as?.items || []
    logs.value = Array.isArray(lg) ? lg : lg?.items || []
    queue.value = q
    overrideCount.value = (Array.isArray(ov) ? ov : ov?.items || []).length
    // 自动展开第一集
    if (episodes.value.length && !openEpisodes.value.length) {
      openEpisodes.value = [episodes.value[0].id]
      loadScenes(episodes.value[0])
    }
  } finally {
    loading.value = false
  }
}

async function loadScenes(ep) {
  if (ep._scenes) return
  ep._loading = true
  try {
    const d = await dramaApi.scenes(id, ep.id)
    ep._scenes = Array.isArray(d) ? d : d?.items || []
  } catch (e) {
    // 同上：分场取不到也要说出来（后端对"集不存在"会给 400）
    ep._scenes = []
    const msg = e?.response?.data?.message || e?.message || '请求失败'
    if (!degraded.value.some((x) => x.startsWith(`第 ${ep.episodeNo} 集分场`))) {
      degraded.value.push(`第 ${ep.episodeNo} 集分场：${msg}`)
    }
  } finally {
    ep._loading = false
  }
}

async function start() {
  await dramaApi.start(id)
  ElMessage.success('已启动')
  startPolling()
  reload()
}

async function onRetry(fromStage) {
  await dramaApi.retry(id, fromStage)
  ElMessage.success(`已从「${STAGE_LABELS[fromStage]}」重试`)
  startPolling()
  reload()
}

/** 应用人工产物后：项目会被重新推入生产，需要接着轮询。 */
async function onApplied() {
  startPolling()
  await reload()
}

/** 只刷新页签角标——保存/撤销覆盖是子组件内部的轻操作，不该触发整页重载（会丢展开状态）。 */
async function refreshOverrideCount() {
  const ov = await dramaApi.overrides(id).catch(() => ({ items: [] }))
  overrideCount.value = (Array.isArray(ov) ? ov : ov?.items || []).length
}

// ------------------------------------------------------------------ 下载
// 资产 / 成片 / 整包三个入口共用 utils/download.js：
// 鉴权、文件名来源、blob 释放时机、失败原因展示都在那边统一处理。

/** 单个媒体资产。 */
function downloadAsset(row) {
  return downloadWithAuth(exportApi.assetUrl(id, row.id), safeFileName(assetName(row)))
}

/** 整集成片（按集）。 */
function downloadFilm(eid) {
  const ep = episodes.value.find((e) => e.id === eid)
  return downloadWithAuth(exportApi.filmUrl(id, eid), safeFileName(filmName(ep)))
}

/** 整剧 ZIP（后端会塞一份 manifest.txt，否则解压出来全是 uuid 文件名）。 */
function downloadPackage() {
  const title = project.value?.title || 'drama'
  return downloadWithAuth(exportApi.packageUrl(id), safeFileName(`${title}-全剧素材.zip`))
}

function assetName(row) {
  const tail = String(row.uri || '').split('/').pop()
  if (tail) return tail
  // uri 缺失时按「类型-id」兜底，总比让浏览器存成无名的 download 强
  return `${(row.assetType || 'asset').toLowerCase()}-${row.id}`
}

function filmName(ep) {
  return `${project.value?.title || 'drama'}-第${ep?.episodeNo ?? ''}集.mp4`
}

/** RUNNING 时每 3 秒刷新进度（含排队位置）。 */
function startPolling() {
  stopPolling()
  timer = setInterval(async () => {
    try {
      const p = await dramaApi.detail(id)
      project.value = p
      const q = await dramaApi.queue(id).catch(() => null)
      queue.value = q
      if (!['RUNNING'].includes(p.status)) {
        stopPolling()
        reload()
      }
    } catch {
      /* 轮询失败静默 */
    }
  }, 3000)
}
function stopPolling() {
  if (timer) {
    clearInterval(timer)
    timer = null
  }
}

// 展开某集时按需加载分场
function onCollapseChange(names) {
  for (const n of names) {
    const ep = episodes.value.find((e) => e.id === n)
    if (ep) loadScenes(ep)
  }
}

onMounted(async () => {
  await reload()
  if (project.value?.status === 'RUNNING') startPolling()
})
onBeforeUnmount(stopPolling)
</script>

<style scoped>
.degraded-list {
  margin: 6px 0 0 0;
  padding-left: 18px;
  line-height: 1.8;
}
.market-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
}
.market-row {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 4px;
  margin-bottom: 8px;
  font-size: 13px;
}
.market-label {
  flex: none;
  width: 68px;
  color: #909399;
}
.market-note {
  margin-top: 4px;
  font-size: 12px;
  line-height: 1.6;
  color: #909399;
}
.stat-label {
  font-size: 12px;
  color: #909399;
  margin-bottom: 6px;
}
.stat-value {
  font-size: 18px;
  font-weight: 600;
}
.ep-title {
  font-weight: 600;
}
.tab-with-badge {
  display: inline-flex;
  align-items: center;
  gap: 6px;
}
.media-cell {
  display: flex;
  gap: 4px;
}
.mock-size {
  color: #e6a23c;
}
.json-box {
  background: #f5f7fa;
  padding: 12px;
  border-radius: 6px;
  max-height: 520px;
  overflow: auto;
  font-size: 12px;
  line-height: 1.5;
  margin: 0;
}
</style>
