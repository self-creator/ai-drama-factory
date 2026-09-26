<template>
  <div class="ov-panel">
    <el-alert type="info" :closable="false" show-icon>
      <template #title>为什么需要人工干预</template>
      只给一个题材就让机器跑完 11 道工序，质量确实不可控。这里可以把**任意一道工序**换成你自己的东西：
      文本类（剧本 / 分镜 / 角色 / 合规 / 质检）直接改结构化内容，素材类（首帧 / 视频 / 配音 / 配乐 / 字幕 / 成片）上传文件。
      提交后点「应用并续跑」，人工产物就会成为该工序的产出，**后面所有工序都照着它往下走**。
    </el-alert>

    <el-row :gutter="16" class="ov-row">
      <!-- 左：工序列表 -->
      <el-col :span="7">
        <el-card shadow="never" class="stage-list">
          <template #header>
            <span>选择工序</span>
            <el-tag v-if="overrideCount" size="small" type="success" effect="dark" style="margin-left: 8px">
              {{ overrideCount }} 项人工产物生效中
            </el-tag>
          </template>
          <div
            v-for="c in contracts"
            :key="c.stage"
            class="stage-item"
            :class="{ active: c.stage === current }"
            @click="select(c)"
          >
            <span class="stage-order">{{ c.order + 1 }}</span>
            <span class="stage-name">{{ c.stageName }}</span>
            <el-tag v-if="overriddenStages.has(c.stage)" size="small" type="success" effect="dark">人工</el-tag>
            <el-tag size="small" effect="plain" :type="c.kind === 'TEXT' ? 'info' : 'warning'">
              {{ c.kind === 'TEXT' ? '文本' : '素材' }}
            </el-tag>
          </div>
        </el-card>
      </el-col>

      <!-- 右：编辑区 -->
      <el-col :span="17">
        <el-card shadow="never" v-loading="ctxLoading">
          <!-- 具名插槽必须是组件的直接子节点：不能裹在 v-if/v-else 的 template 里 -->
          <template #header>
            <div v-if="ctx" class="head">
                <span class="title">{{ ctx.stageName }}</span>
                <el-tag size="small" :type="ctx.kind === 'TEXT' ? 'info' : 'warning'" effect="plain">
                  {{ ctx.kind === 'TEXT' ? '文本类' : '素材类' }}
                </el-tag>
                <el-tag v-if="ctx.overridden" size="small" type="success" effect="dark">已人工覆盖</el-tag>
                <el-tag v-else size="small" effect="plain">当前为机器产出</el-tag>
                <span v-if="ctx.overrides?.length" class="muted">
                  （{{ ctx.overrides.length }} 项：{{ ctx.overrides.map((o) => o.slotLabel).join('、') }}）
                </span>
            </div>
            <span v-else class="muted">人工干预</span>
          </template>

          <div v-if="!ctx" class="empty-note">选择左侧任意一道工序开始干预</div>
          <div v-else>
            <el-alert type="warning" :closable="false" class="mb" show-icon>
              <template #title>{{ ctx.rationale }}</template>
            </el-alert>

            <!-- 如实告知这一环由谁提供：mock 插件不读上游，人工内容不会反映到它的产物上 -->
            <el-alert v-if="ctx.mock" type="error" :closable="false" class="mb" show-icon>
              <template #title>
                当前这一环由 mock 提供（{{ ctx.activeProvider }}）——人工产物会被记录并传给下游，但 mock 插件不读上游内容
              </template>
              想让改动真正落到产物上，去「模型中心」把 <b>{{ ctx.activeCapability }}</b> 切到真实 provider（silflow / volc-ark）；
              或者改干预「素材类」工序（首帧 / 视频 / 成片）—— 那类替换会直接体现在资产与成片上。
            </el-alert>
            <el-alert v-else-if="ctx.activeProvider" type="success" :closable="false" class="mb" show-icon>
              <template #title>
                这一环由 {{ ctx.activeProvider }} 提供，会真实读取你提供的内容
              </template>
            </el-alert>

            <!-- ================= 文本类 ================= -->
            <template v-if="ctx.kind === 'TEXT'">
              <div class="toolbar">
                <span class="muted">让 AI 帮你改一版：</span>
                <el-select v-model="instruction" size="small" style="width: 150px">
                  <el-option v-for="p in INSTRUCTIONS" :key="p" :label="p" :value="p" />
                </el-select>
                <el-button
                  size="small"
                  type="primary"
                  plain
                  :loading="optimizing"
                  :disabled="!jsonValid || !filteredFields.length"
                  @click="optimizeAll"
                >
                  <el-icon><MagicStick /></el-icon>批量优化 {{ filteredFields.length }} 段
                </el-button>
                <span class="muted">（逐段改写、不动 JSON 结构；点「保存文本」后才生效）</span>
              </div>

              <el-input
                v-model="payloadText"
                type="textarea"
                :rows="16"
                spellcheck="false"
                class="json-editor"
                placeholder="按下方「格式示例」填写结构化内容"
              />
              <div class="json-state">
                <el-tag v-if="jsonValid" size="small" type="success" effect="plain">JSON 合法</el-tag>
                <el-tag v-else size="small" type="danger" effect="plain">JSON 有误：{{ jsonError }}</el-tag>
                <span class="muted">{{ payloadText.length }} 字符</span>
                <el-button link type="primary" size="small" @click="fillFromCurrent">用当前内容重新填充</el-button>
              </div>

              <!-- AI 产物不是结构化 JSON（旧数据 / 第三方 provider 行为异常）时的兜底说明 -->
              <el-alert v-if="templatePrefilled" type="warning" :closable="false" class="mb" show-icon>
                <template #title>
                  「{{ ctx.stageName }}」现有的 AI 产物不是结构化 JSON，无法逐字段编辑 —— 已为你填入标准模板
                </template>
                按模板填好后点「保存文本」，你的内容就会成为这一环的人工产物，并从这里往下游走。
              </el-alert>

              <!-- 逐字段优化 -->
              <el-collapse class="mb">
                <el-collapse-item name="1">
                  <template #title>
                    <span>逐字段优化（{{ textFields.length }} 段可改文本）</span>
                    <span class="muted" style="margin-left: 8px">—— 整段 JSON 交给 LLM 容易改坏结构，按字段改最稳</span>
                  </template>
                  <el-input
                    v-model="fieldFilter"
                    size="small"
                    placeholder="按路径或内容筛选，如 visualPrompt / 台词"
                    clearable
                    class="mb"
                  />
                  <el-table :data="filteredFields" size="small" max-height="320" stripe>
                    <el-table-column prop="path" label="字段路径" width="230" show-overflow-tooltip />
                    <el-table-column prop="value" label="当前内容" min-width="260" show-overflow-tooltip />
                    <el-table-column label="操作" width="90">
                      <template #default="{ row }">
                        <el-button
                          size="small"
                          link
                          type="primary"
                          :loading="row._loading"
                          @click="optimizeField(row)"
                        >
                          优化
                        </el-button>
                      </template>
                    </el-table-column>
                    <template #empty><div class="empty-note">没有可优化的文本字段</div></template>
                  </el-table>
                </el-collapse-item>
              </el-collapse>

              <el-collapse class="mb">
                <el-collapse-item title="格式示例（可复制后改写）" name="2">
                  <pre class="json-box">{{ ctx.template }}</pre>
                  <div class="muted" style="margin-top: 8px">字段说明：</div>
                  <ul class="field-list">
                    <li v-for="(f, i) in ctx.fields || []" :key="i">{{ f }}</li>
                  </ul>
                </el-collapse-item>
              </el-collapse>
            </template>

            <!-- ================= 素材类 ================= -->
            <template v-else>
              <div class="upload-row">
                <span class="muted">替换范围：</span>
                <el-input-number v-model="episodeNo" :min="0" size="small" style="width: 110px" />
                <span class="muted">集（0 = 整剧）</span>
                <el-input-number v-model="sceneNo" :min="0" size="small" style="width: 110px" />
                <span class="muted">场（0 = 整集）</span>
              </div>
              <div class="upload-row">
                <el-upload
                  :auto-upload="false"
                  :show-file-list="false"
                  :accept="accept"
                  :on-change="onPick"
                >
                  <el-button type="primary" :icon="Upload" :loading="uploading">选择文件上传</el-button>
                </el-upload>
                <span class="muted">
                  支持 {{ (ctx.extensions || []).join(' / ') }}，单文件 ≤ 200MB
                  <template v-if="picked"> · 已选：{{ picked.name }}（{{ formatBytes(picked.size) }}）</template>
                </span>
                <el-button v-if="picked" :loading="uploading" type="success" @click="doUpload">
                  确认上传
                </el-button>
              </div>
              <el-alert v-if="ctx.assets?.some((a) => a.manual)" type="success" :closable="false" class="mb" show-icon>
                <template #title>已有 {{ ctx.assets.filter((a) => a.manual).length }} 份人工素材在这个工序生效</template>
              </el-alert>

              <div class="muted mb">该工序已产出的素材（人工上传的会标出来）：</div>
              <el-table :data="ctx.assets || []" size="small" max-height="300" stripe>
                <el-table-column label="来源" width="90">
                  <template #default="{ row }">
                    <el-tag size="small" :type="row.manual ? 'success' : 'info'" effect="plain">
                      {{ row.manual ? '人工' : '机器' }}
                    </el-tag>
                  </template>
                </el-table-column>
                <el-table-column label="提供者" width="110">
                  <template #default="{ row }">{{ providerLabel(row.providerId) || '—' }}</template>
                </el-table-column>
                <el-table-column label="集/场" width="80">
                  <template #default="{ row }">{{ row.episodeNo || '-' }} / {{ row.sceneNo || '-' }}</template>
                </el-table-column>
                <el-table-column label="体积" width="100">
                  <template #default="{ row }">{{ formatBytes(row.sizeBytes) }}</template>
                </el-table-column>
                <el-table-column label="时长" width="90">
                  <template #default="{ row }">{{ row.durationMs ? formatDuration(row.durationMs) : '—' }}</template>
                </el-table-column>
                <el-table-column prop="uri" label="URI" min-width="200" show-overflow-tooltip>
                  <template #default="{ row }"><span class="mono">{{ row.uri }}</span></template>
                </el-table-column>
                <template #empty><div class="empty-note">该工序还没有产出素材（先跑一次，或直接上传你的）</div></template>
              </el-table>

              <div v-if="ctx.overrides?.length" class="mb" style="margin-top: 16px">
                <div class="muted mb">人工覆盖明细（可单独撤销）：</div>
                <el-table :data="ctx.overrides" size="small" stripe>
                  <el-table-column prop="slotLabel" label="范围" width="150" />
                  <el-table-column prop="mimeType" label="类型" width="140" />
                  <el-table-column label="体积" width="100">
                    <template #default="{ row }">{{ formatBytes(row.sizeBytes) }}</template>
                  </el-table-column>
                  <el-table-column label="时长" width="90">
                    <template #default="{ row }">{{ row.durationMs ? formatDuration(row.durationMs) : '—' }}</template>
                  </el-table-column>
                  <el-table-column prop="note" label="备注" min-width="140" show-overflow-tooltip />
                  <el-table-column label="操作" width="90">
                    <template #default="{ row }">
                      <el-button size="small" link type="danger" @click="revokeSlot(row)">撤销</el-button>
                    </template>
                  </el-table-column>
                </el-table>
              </div>
            </template>

            <!-- ================= 提交区 ================= -->
            <div class="submit-bar">
              <div class="submit-hint">
                <template v-if="isLastStage">
                  这是最后一道工序 —— 应用后人工产物直接作为成品，项目标记为 COMPLETED。
                </template>
                <template v-else>
                  应用后不再跑「{{ ctx.stageName }}」，改从「{{ nextStageName }}」继续 —— 下游全部跟着你的内容走。
                </template>
              </div>
              <div class="submit-actions">
                <el-button v-if="ctx.overridden" @click="revokeAll">撤销全部覆盖</el-button>
                <el-button
                  v-if="ctx.kind === 'TEXT'"
                  type="primary"
                  plain
                  :loading="saving"
                  :disabled="!jsonValid"
                  @click="saveText"
                >
                  保存文本
                </el-button>
                <el-button
                  type="primary"
                  :loading="applying"
                  :disabled="ctx.kind === 'TEXT' ? !jsonValid || !dirty : !ctx.overridden"
                  @click="apply"
                >
                  {{ isLastStage ? '应用人工成片（标记完成）' : `应用并从「${nextStageName}」续跑` }}
                </el-button>
              </div>
            </div>
          </div>
        </el-card>
      </el-col>
    </el-row>
  </div>
</template>

<script setup>
import { ref, computed, watch, onMounted } from 'vue'
import { ElMessage, ElMessageBox, ElNotification } from 'element-plus'
import { Upload, MagicStick } from '@element-plus/icons-vue'
import { dramaApi } from '@/api/drama'
import { formatBytes, formatDuration } from '@/utils/format'
import { providerLabel } from '@/utils/constants'

const props = defineProps({
  projectId: { type: String, required: true },
})
const emit = defineEmits(['applied', 'changed'])

/** 覆盖条数变化时通知父组件刷新页签角标（覆盖的来源不止这一个面板）。 */
function notifyChanged() {
  emit('changed')
}

const INSTRUCTIONS = ['增强画面感', '更紧凑', '口语化', '加悬疑感', '温情一点', '扩写细节']
/** 批量优化的单次上限：真实 LLM 每段数秒，不设上限会让用户以为页面卡死。 */
const BATCH_LIMIT = 8

const contracts = ref([])
const overrides = ref([])
const current = ref('')
const ctx = ref(null)
const ctxLoading = ref(false)
const payloadText = ref('')
const dirty = ref(false)
const instruction = ref('增强画面感')
const saving = ref(false)
const applying = ref(false)
const optimizing = ref(false)
const uploading = ref(false)
const picked = ref(null)
const episodeNo = ref(0)
const sceneNo = ref(0)
const fieldFilter = ref('')
const textFields = ref([])

const overriddenStages = computed(() => new Set(overrides.value.map((o) => o.stage)))
const overrideCount = computed(() => overrides.value.length)
const accept = computed(() => (ctx.value?.extensions || []).map((e) => '.' + e).join(','))
const isLastStage = computed(() => (ctx.value?.order ?? 0) >= contracts.value.length - 1)
const nextStageName = computed(() => {
  const idx = contracts.value.findIndex((c) => c.stage === ctx.value?.stage)
  return contracts.value[idx + 1]?.stageName || ''
})

const jsonError = ref('')
/** 是否因为"现有产物不是结构化 JSON"而预填了标准模板（用于给出解释性提示）。 */
const templatePrefilled = ref(false)
const jsonValid = computed(() => {
  if (!payloadText.value.trim()) return false
  try {
    JSON.parse(payloadText.value)
    return true
  } catch (e) {
    return false
  }
})

watch(payloadText, () => {
  dirty.value = true
  try {
    JSON.parse(payloadText.value)
    jsonError.value = ''
  } catch (e) {
    jsonError.value = String(e.message || e).slice(0, 80)
  }
  refreshFields()
})

const filteredFields = computed(() => {
  const q = fieldFilter.value.trim().toLowerCase()
  const list = q
    ? textFields.value.filter(
        (f) => f.path.toLowerCase().includes(q) || f.value.toLowerCase().includes(q),
      )
    : textFields.value
  return list.slice(0, 80)
})

/** 从当前 JSON 里挑出所有"像文案"的字符串叶子（路径 + 值）。 */
function refreshFields() {
  if (!jsonValid.value) {
    textFields.value = []
    return
  }
  try {
    const root = JSON.parse(payloadText.value)
    const out = []
    collect(root, '', out)
    textFields.value = out
  } catch {
    textFields.value = []
  }
}

function collect(node, path, out) {
  if (typeof node === 'string') {
    if (node.trim().length >= 4) out.push({ path, value: node, _loading: false })
    return
  }
  if (Array.isArray(node)) {
    node.forEach((v, i) => collect(v, `${path}[${i}]`, out))
    return
  }
  if (node && typeof node === 'object') {
    for (const [k, v] of Object.entries(node)) collect(v, path ? `${path}.${k}` : k, out)
  }
}

/** 按 "a.b[0].c" 形式的路径写回。 */
function setByPath(root, path, value) {
  const tokens = []
  for (const part of path.split('.')) {
    const m = part.match(/^([^[]*)((\[\d+\])*)$/)
    if (!m) return false
    if (m[1]) tokens.push(m[1])
    for (const idx of m[2].match(/\d+/g) || []) tokens.push(Number(idx))
  }
  let cur = root
  for (let i = 0; i < tokens.length - 1; i++) cur = cur[tokens[i]]
  if (cur == null) return false
  cur[tokens[tokens.length - 1]] = value
  return true
}

async function loadContracts() {
  const res = await dramaApi.overrideContracts(props.projectId)
  contracts.value = Array.isArray(res) ? res : res?.items || []
}

async function loadOverrides() {
  const res = await dramaApi.overrides(props.projectId)
  overrides.value = Array.isArray(res) ? res : res?.items || []
}

async function select(c) {
  current.value = c.stage
  await loadContext()
}

async function loadContext() {
  if (!current.value) return
  ctxLoading.value = true
  try {
    ctx.value = await dramaApi.editContext(props.projectId, current.value)
    const c = ctx.value
    // 只有"结构化 JSON"才值得原样回显；否则用户拿到的是一坨没法编辑的文本，
    // 不如直接给标准模板起步（同时用 templatePrefilled 把原因讲清楚）。
    const hasPayload = !!c.currentPayload
    const usable = c.kind === 'TEXT' && c.currentPayloadValid === true && hasPayload
    if (c.kind === 'TEXT') {
      // 只有"有 AI 产物但不能编辑"才需要解释；压根没跑过时给模板是理所当然的，不用告警
      templatePrefilled.value = hasPayload && !usable && !!c.template
      payloadText.value = usable ? c.currentPayload : c.template || c.currentPayload || ''
    } else {
      templatePrefilled.value = false
      payloadText.value = ''
    }
    dirty.value = false
    picked.value = null
    await loadOverrides()
  } finally {
    ctxLoading.value = false
  }
}

function fillFromCurrent() {
  const c = ctx.value
  const hasPayload = !!c?.currentPayload
  const usable = c?.kind === 'TEXT' && c.currentPayloadValid === true && hasPayload
  payloadText.value = usable ? c.currentPayload : c?.template || c?.currentPayload || ''
  if (usable) {
    ElMessage.success('已用当前生效内容重新填充')
  } else if (hasPayload) {
    ElMessage.warning('当前内容不是结构化 JSON，已重新填入标准模板')
  } else {
    ElMessage.success('这一环还没有 AI 产物，已填入标准模板')
  }
}

// ---------------------------------------------------------------- 文本

async function saveText() {
  saving.value = true
  try {
    const res = await dramaApi.saveOverride(props.projectId, current.value, {
      payload: payloadText.value,
    })
    ElMessage.success(res?.message || '已保存')
    dirty.value = false
    await loadContext()
    notifyChanged()
  } finally {
    saving.value = false
  }
}

/**
 * 批量优化：逐段改写字符串叶子，**绝不动 JSON 结构**。
 *
 * 早先这里是"把整段 JSON 交给优化器"——那是个错误设计：优化器是给"一段文本"用的，
 * 把 JSON 喂进去会得到"在 JSON 末尾追加词句"，直接把结构改坏、保存按钮被禁用，
 * 用户看到的是"点了没反应"。改成逐段替换后，结构天然合法，且每段都能单独核对。
 */
async function optimizeAll() {
  const list = filteredFields.value.slice(0, BATCH_LIMIT)
  if (!list.length) {
    ElMessage.warning('没有可优化的文本字段')
    return
  }
  const total = textFields.value.length
  const tail = total > list.length
    ? `\n\n共 ${total} 段，本次只处理前 ${BATCH_LIMIT} 段（避免等待过久）；筛掉不要的后再点可换一批。`
    : ''
  await ElMessageBox.confirm(
    `将逐段优化 ${list.length} 段文本，要求：${instruction.value}。${tail}\n\n`
    + '优化只改文本内容、不动 JSON 结构；完成后仍需点「保存文本」才生效。',
    '批量优化',
    { type: 'info', confirmButtonText: '开始' },
  )

  optimizing.value = true
  let done = 0
  let failed = 0
  let provider = ''
  let isMock = false
  try {
    const root = JSON.parse(payloadText.value)
    for (const f of list) {
      try {
        const res = await dramaApi.optimizeText(props.projectId, current.value, {
          text: f.value,
          instruction: instruction.value,
          field: f.path,
        })
        provider = res.providerId
        isMock = !!res.mock
        if (setByPath(root, f.path, res.text)) {
          done++
        } else {
          failed++
        }
      } catch {
        // 单段失败不毁整批：继续剩下的，最后如实报出成功/失败数
        failed++
      }
    }
    payloadText.value = JSON.stringify(root, null, 2)
    dirty.value = true
    ElNotification({
      title: isMock ? '已用本地规则改写' : `已由 ${provider} 优化`,
      message: `成功 ${done} 段${failed ? `，失败 ${failed} 段` : ''}，JSON 结构未改动。记得点「保存文本」才生效。`,
      type: failed ? 'warning' : isMock ? 'warning' : 'success',
      duration: 8000,
    })
  } finally {
    optimizing.value = false
  }
}

async function optimizeField(row) {
  row._loading = true
  try {
    const res = await dramaApi.optimizeText(props.projectId, current.value, {
      text: row.value,
      instruction: instruction.value,
      field: row.path,
    })
    notifyOptimized(res)
    await ElMessageBox.confirm(
      `字段 ${row.path}\n\n原文：${row.value}\n\n优化后：${res.text}`,
      '替换这一段？',
      { confirmButtonText: '替换', cancelButtonText: '不用', type: 'info' },
    )
      .then(() => {
        const root = JSON.parse(payloadText.value)
        if (setByPath(root, row.path, res.text)) {
          payloadText.value = JSON.stringify(root, null, 2)
          ElMessage.success('已替换，记得点「保存文本」')
        } else {
          ElMessage.error('路径定位失败，请手动修改')
        }
      })
      .catch(() => {})
  } finally {
    row._loading = false
  }
}

function notifyOptimized(res) {
  // 如实告知：是本地规则改写还是真的 LLM 润色（providerId 里带 mock 就是规则实现）
  ElNotification({
    title: res.mock ? '已用本地规则改写' : `已由 ${providerLabel(res.providerId)} 优化`,
    message: res.notes || '',
    type: res.mock ? 'warning' : 'success',
    duration: 8000,
  })
}

// ---------------------------------------------------------------- 素材

function onPick(file) {
  picked.value = file.raw || file
}

async function doUpload() {
  if (!picked.value) return
  uploading.value = true
  try {
    const fd = new FormData()
    fd.append('file', picked.value)
    fd.append('episodeNo', String(episodeNo.value || 0))
    fd.append('sceneNo', String(sceneNo.value || 0))
    fd.append('note', '前端上传')
    const res = await dramaApi.uploadOverride(props.projectId, current.value, fd)
    ElMessage.success(res?.message || '上传成功')
    picked.value = null
    await loadContext()
    notifyChanged()
  } finally {
    uploading.value = false
  }
}

async function revokeSlot(row) {
  await ElMessageBox.confirm(
    `撤销「${row.stageName}」在 ${row.slotLabel} 的人工覆盖？该范围会回到机器产出。`,
    '撤销确认',
    { type: 'warning' },
  )
  const res = await dramaApi.revokeOverride(props.projectId, row.stage, {
    episodeNo: row.episodeNo,
    sceneNo: row.sceneNo,
  })
  ElMessage.success(res?.message || '已撤销')
  await loadContext()
  notifyChanged()
}

async function revokeAll() {
  await ElMessageBox.confirm(
    `撤销「${ctx.value.stageName}」的全部人工覆盖？该工序会回到机器产出。`,
    '撤销确认',
    { type: 'warning' },
  )
  const res = await dramaApi.revokeOverride(props.projectId, current.value)
  ElMessage.success(res?.message || '已撤销')
  await loadContext()
  notifyChanged()
}

// ---------------------------------------------------------------- 应用

async function apply() {
  const tip = isLastStage.value
    ? '人工产物将直接作为成品，项目标记为 COMPLETED。'
    : `不再跑「${ctx.value.stageName}」，改从「${nextStageName.value}」继续，后面的工序会全部跟着你的内容走。`
  await ElMessageBox.confirm(tip, '应用人工产物', { type: 'info' })
  applying.value = true
  try {
    const res = await dramaApi.applyOverride(props.projectId, current.value)
    ElMessage.success(res?.message || '已应用')
    emit('applied')
    await loadContext()
  } finally {
    applying.value = false
  }
}

onMounted(async () => {
  await loadContracts()
  await loadOverrides()
  if (contracts.value.length) {
    await select(contracts.value[0])
  }
})

defineExpose({ reload: loadOverrides })
</script>

<style scoped>
.ov-row {
  margin-top: 16px;
}
.stage-list :deep(.el-card__body) {
  padding: 6px;
  max-height: 640px;
  overflow: auto;
}
.stage-item {
  display: flex;
  align-items: center;
  gap: 6px;
  padding: 8px 10px;
  border-radius: 6px;
  cursor: pointer;
  font-size: 13px;
  transition: background 0.15s;
}
.stage-item:hover {
  background: var(--el-fill-color-light);
}
.stage-item.active {
  background: var(--el-color-primary-light-9);
  font-weight: 600;
}
.stage-order {
  width: 18px;
  height: 18px;
  line-height: 18px;
  text-align: center;
  border-radius: 50%;
  background: var(--el-fill-color-dark);
  font-size: 11px;
  flex: none;
}
.stage-name {
  flex: 1;
}
.head {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}
.title {
  font-weight: 600;
  font-size: 15px;
}
.mb {
  margin-bottom: 12px;
}
.toolbar {
  display: flex;
  align-items: center;
  gap: 8px;
  margin-bottom: 8px;
  flex-wrap: wrap;
}
.upload-row {
  display: flex;
  align-items: center;
  gap: 8px;
  margin-bottom: 12px;
  flex-wrap: wrap;
}
.json-editor :deep(textarea) {
  font-family: ui-monospace, Consolas, monospace;
  font-size: 12px;
  line-height: 1.6;
}
.json-state {
  display: flex;
  align-items: center;
  gap: 10px;
  margin: 8px 0 12px;
}
.json-box {
  background: var(--el-fill-color-light);
  padding: 12px;
  border-radius: 6px;
  max-height: 320px;
  overflow: auto;
  font-size: 12px;
  line-height: 1.5;
  margin: 0;
}
.field-list {
  margin: 6px 0 0;
  padding-left: 20px;
  font-size: 12px;
  color: var(--el-text-color-regular);
  line-height: 1.8;
}
.submit-bar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  margin-top: 20px;
  padding: 12px 16px;
  border-radius: 8px;
  background: var(--el-fill-color-light);
  flex-wrap: wrap;
}
.submit-hint {
  font-size: 12px;
  color: var(--el-text-color-regular);
  flex: 1;
  min-width: 240px;
}
.submit-actions {
  display: flex;
  gap: 8px;
}
.muted {
  color: var(--el-text-color-secondary);
  font-size: 12px;
}
.mono {
  font-family: ui-monospace, Consolas, monospace;
  font-size: 11px;
}
.empty-note {
  color: var(--el-text-color-secondary);
  font-size: 13px;
  padding: 12px 0;
}
</style>
