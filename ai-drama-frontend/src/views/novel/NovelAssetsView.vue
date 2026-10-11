<template>
  <div class="page">
    <PageHeader title="资产明细" subtitle="查看任一任务的完整产出：台词/分镜提示词、角色定妆图、场景图、分镜视频、成片" />

    <!-- 项目选择 + 操作 -->
    <el-card shadow="never" class="mb">
      <div class="toolbar">
        <div class="toolbar-left">
          <el-select v-model="currentId" filterable placeholder="选择任务" style="width: 360px" @change="onSelectProject">
            <el-option v-for="p in projects" :key="p.id" :label="projectLabel(p)" :value="p.id" />
          </el-select>
          <el-tag v-if="detail" :type="statusType(detail.status)" size="small" class="ml8">
            {{ statusTextOf(detail.status) }}</el-tag>
        </div>
        <div class="toolbar-right">
          <el-button :loading="artifactsLoading" @click="rescanArtifacts">重扫盘</el-button>
          <el-button type="primary" plain @click="openFlow">去流程页</el-button>
        </div>
      </div>
    </el-card>

    <!-- 无项目提示 -->
    <el-empty v-if="!projects.length" description="暂无任务，去「生成编剧」页新建一个" />

    <!-- 资产明细（精选展示） -->
    <template v-else-if="detail">
      <!-- ① 台词与分镜提示词 -->
      <el-card shadow="never" class="mb">
        <template #header>
          <b>① 台词与分镜</b>
          <el-tag size="small" class="ml8">{{ shots.length }} 镜</el-tag>
          <span class="hint ml8">分镜表 + 分镜 JSON 提示词（唯一保留的 JSON）</span>
        </template>
        <el-table v-if="shots.length" :data="shots" size="small" border class="mb8">
          <el-table-column prop="shot_id" label="镜号" width="80" />
          <el-table-column prop="visual" label="画面" min-width="240" show-overflow-tooltip />
          <el-table-column label="台词" min-width="220">
            <template #default="{ row }">
              <span v-if="(row.lines || []).length">{{ (row.lines || []).join(' / ') }}</span>
              <el-tag v-else size="small" type="info">无台词镜</el-tag>
            </template>
          </el-table-column>
          <el-table-column prop="frames" label="帧数" width="70" />
        </el-table>
        <el-collapse v-if="storyboardJson">
          <el-collapse-item title="查看分镜 JSON 提示词（storyboard.json）" name="sb">
            <pre class="json-view">{{ storyboardJson }}</pre>
          </el-collapse-item>
        </el-collapse>
        <span v-if="!shots.length" class="hint">暂无分镜（编剧环节尚未完成）</span>
      </el-card>

      <!-- ② 角色定妆图（含出图提示词） -->
      <el-card shadow="never" class="mb">
        <template #header>
          <b>② 角色定妆图</b>
          <el-tag size="small" class="ml8">{{ charCards.length }}</el-tag>
          <span class="hint ml8">图片 + 出图提示词</span>
        </template>
        <el-row v-if="charCards.length" :gutter="10">
          <el-col v-for="c in charCards" :key="c.file" :xs="24" :sm="12" :md="8" :lg="6" class="mb8">
            <el-card shadow="hover" body-style="padding:6px">
              <el-image :src="rawUrl(c.file)" fit="cover" style="width:100%;height:150px"
                :preview-src-list="[rawUrl(c.file)]" preview-teleported />
              <div class="asset-name">
                <b>{{ c.name }}</b>
                <el-tag v-if="c.source === 'user-upload'" size="small" type="success">已替换</el-tag>
                <el-tag v-else-if="c.source === 'ai-regenerated'" size="small" type="warning">已重生成</el-tag>
              </div>
              <div class="prompt-box" :title="c.prompt">{{ c.prompt }}</div>
            </el-card>
          </el-col>
        </el-row>
        <span v-else class="hint">暂无角色定妆图（素材环节尚未生成）</span>
      </el-card>

      <!-- ③ 场景图（含出图提示词） -->
      <el-card shadow="never" class="mb">
        <template #header>
          <b>③ 场景图</b>
          <el-tag size="small" class="ml8">{{ sceneCards.length }}</el-tag>
          <span class="hint ml8">图片 + 出图提示词</span>
        </template>
        <el-row v-if="sceneCards.length" :gutter="10">
          <el-col v-for="s in sceneCards" :key="s.file" :xs="24" :sm="12" :md="8" :lg="6" class="mb8">
            <el-card shadow="hover" body-style="padding:6px">
              <el-image :src="rawUrl(s.file)" fit="cover" style="width:100%;height:150px"
                :preview-src-list="[rawUrl(s.file)]" preview-teleported />
              <div class="asset-name">
                <b>{{ s.name }}</b>
                <el-tag v-if="s.source === 'user-upload'" size="small" type="success">已替换</el-tag>
                <el-tag v-else-if="s.source === 'ai-regenerated'" size="small" type="warning">已重生成</el-tag>
              </div>
              <div class="prompt-box" :title="s.prompt">{{ s.prompt }}</div>
            </el-card>
          </el-col>
        </el-row>
        <span v-else class="hint">暂无场景图（素材环节尚未生成）</span>
      </el-card>

      <!-- ④ 分镜视频 -->
      <el-card shadow="never" class="mb">
        <template #header>
          <b>④ 分镜视频</b>
          <el-tag size="small" class="ml8">{{ shotVideos.length }}</el-tag>
          <span class="hint ml8">每镜一段（优先带对白音轨版）</span>
        </template>
        <el-row v-if="shotVideos.length" :gutter="10">
          <el-col v-for="v in shotVideos" :key="v.path" :xs="24" :sm="12" :md="8" :lg="6" class="mb8">
            <el-card shadow="hover" body-style="padding:6px">
              <video :src="rawUrl(v.path)" controls preload="metadata"
                style="width:100%;height:150px;object-fit:cover" />
              <div class="artifact-meta">
                <span class="artifact-name" :title="v.name">{{ v.name }}</span>
                <el-tag v-if="v.shot" size="small" type="primary">{{ v.shot }}</el-tag>
              </div>
            </el-card>
          </el-col>
        </el-row>
        <span v-else class="hint">暂无分镜视频（出片环节尚未完成）</span>
      </el-card>

      <!-- ⑤ 成片 -->
      <el-card shadow="never" class="mb">
        <template #header>
          <b>⑤ 成片</b>
          <el-tag size="small" class="ml8">{{ finalFilms.length }}</el-tag>
          <span class="hint ml8">最终交付成片</span>
        </template>
        <el-row v-if="finalFilms.length" :gutter="10">
          <el-col v-for="f in finalFilms" :key="f.path" :xs="24" :sm="12" :md="8" :lg="6" class="mb8">
            <el-card shadow="hover" body-style="padding:6px">
              <video :src="rawUrl(f.path)" controls preload="metadata"
                style="width:100%;height:150px;object-fit:cover" />
              <div class="artifact-meta">
                <span class="artifact-name" :title="f.name">{{ f.name }}</span>
                <span class="artifact-size">{{ formatBytes(f.size) }}</span>
              </div>
            </el-card>
          </el-col>
        </el-row>
        <span v-else class="hint">暂无成片（出片环节尚未完成）</span>
      </el-card>
    </template>
  </div>
</template>

<script setup>
import { computed, onMounted, ref } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ElMessage } from 'element-plus'
import { novelDirectApi } from '@/api/novelDirect'
import PageHeader from '@/components/PageHeader.vue'
import { statusTextOf, statusType } from '@/utils/novelDirectStatus'
import { formatBytes } from '@/utils/format'

const route = useRoute()
const router = useRouter()

const projects = ref([])
const currentId = ref(null)
const detail = ref(null)
const artifacts = ref({ totalCount: 0, totalSize: 0, groups: {} })
const artifactsLoading = ref(false)

function projectLabel(p) {
  return p.title ? `#${p.id} · ${p.title}` : `#${p.id}（未命名）`
}

// ── 精选资产 computed ────────────────────────────────────────
const shots = computed(() => detail.value?.storyboard?.shots || [])
const storyboardJson = computed(() => {
  const sb = detail.value?.storyboard
  return sb ? JSON.stringify(sb, null, 2) : ''
})
const charCards = computed(() => (detail.value?.assets?.cards) || [])
const sceneCards = computed(() => (detail.value?.assets?.scenes) || [])

/** 分镜视频：artifacts.shots 组里 kind=video，每个 shot 去重（优先带对白音轨的 -audio 版）。 */
const shotVideos = computed(() => {
  const items = (artifacts.value.groups?.shots?.items) || []
  const byShot = {}
  for (const v of items.filter(a => a.kind === 'video')) {
    const key = v.shot || v.name
    const isAudio = (v.name || '').toLowerCase().includes('-audio')
    if (!byShot[key] || isAudio) byShot[key] = v
  }
  return Object.values(byShot).sort((a, b) => String(a.shot || a.name).localeCompare(String(b.shot || b.name)))
})

/** 成片：artifacts.delivery 组里 kind=video（_交付版 / assembled 等）。 */
const finalFilms = computed(() => {
  const items = (artifacts.value.groups?.delivery?.items) || []
  return items.filter(a => a.kind === 'video')
})

// ── 数据加载 ─────────────────────────────────────────────────
async function loadProjects() {
  try {
    const r = await novelDirectApi.list(1, 200)
    projects.value = r.items || []
  } catch (e) {
    ElMessage.error(e?.response?.data?.message || e.message || '任务列表加载失败')
  }
}

async function selectProject(id) {
  currentId.value = id
  detail.value = null
  artifacts.value = { totalCount: 0, totalSize: 0, groups: {} }
  if (!id) return
  try {
    const d = await novelDirectApi.detail(id)
    detail.value = d
    if (d?.projectDir) loadArtifacts(id)
  } catch (e) {
    ElMessage.error(e?.response?.data?.message || e.message || '任务详情加载失败')
  }
}

function onSelectProject(id) {
  // 同步 URL，方便刷新/分享定位到同一任务
  router.replace({ name: 'novel-assets', query: { id } })
  selectProject(id)
}

async function loadArtifacts(id) {
  artifactsLoading.value = true
  try {
    artifacts.value = await novelDirectApi.artifacts(id)
  } catch (e) {
    ElMessage.error(e?.response?.data?.message || e.message || '产出资产加载失败')
  } finally {
    artifactsLoading.value = false
  }
}

/** "重扫盘"按钮：重扫盘 + upsert 落库（补新文件、更新 size/mtime）。 */
async function rescanArtifacts() {
  if (!currentId.value) return
  artifactsLoading.value = true
  try {
    artifacts.value = await novelDirectApi.scanArtifacts(currentId.value)
    ElMessage.success('已重扫盘并落库（' + (artifacts.value.totalCount || 0) + ' 项）')
  } catch (e) {
    ElMessage.error(e?.response?.data?.message || e.message || '重扫失败')
  } finally {
    artifactsLoading.value = false
  }
}

function openFlow() {
  router.push({ name: 'novel-direct', query: { id: currentId.value } })
}

/** 给后端 /file-raw 的 URL（带白名单 + 跨域 escape）。 */
function rawUrl(path) {
  return '/api/novel-direct/file-raw?path=' + encodeURIComponent(path)
}

onMounted(async () => {
  await loadProjects()
  const qid = route.query.id ? Number(route.query.id) : null
  // 优先 URL 指定的 id；否则默认最近一个任务
  const target = qid || (projects.value[0]?.id ?? null)
  if (target) selectProject(target)
})
</script>

<style scoped>
.mb { margin-bottom: 16px; }
.mb8 { margin-bottom: 8px; }
.ml8 { margin-left: 8px; }
.hint { color: var(--el-text-color-secondary); font-size: 12px; }
.toolbar { display: flex; align-items: center; justify-content: space-between; flex-wrap: wrap; gap: 8px; }
.toolbar-left { display: flex; align-items: center; gap: 8px; }
.asset-name { font-size: 12px; margin-top: 4px; display: flex; align-items: center; gap: 4px; }
.artifact-meta { display: flex; justify-content: space-between; align-items: center; margin-top: 4px; font-size: 12px; }
.artifact-name { overflow: hidden; text-overflow: ellipsis; white-space: nowrap; max-width: 70%; }
.artifact-size { color: var(--el-text-color-secondary); flex-shrink: 0; }
.prompt-box {
  margin-top: 4px; font-size: 12px; color: var(--el-text-color-secondary);
  line-height: 1.5; display: -webkit-box; -webkit-line-clamp: 3; -webkit-box-orient: vertical; overflow: hidden;
  word-break: break-all;
}
.json-view {
  white-space: pre-wrap; word-break: break-word; line-height: 1.6; max-height: 50vh; overflow: auto;
  font-family: 'Consolas', 'Microsoft YaHei', monospace; font-size: 13px;
  background: var(--el-fill-color-light); border-radius: 4px; padding: 10px; margin: 0;
}
</style>
