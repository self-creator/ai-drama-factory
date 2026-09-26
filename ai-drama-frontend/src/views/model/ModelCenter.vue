<template>
  <div class="page" v-loading="loading">
    <PageHeader title="模型选型" subtitle="三家平台价格目录 · 四种策略智能选型 · 模拟数据覆盖度披露">
      <template #actions>
        <el-button :icon="Refresh" @click="load">刷新</el-button>
      </template>
    </PageHeader>

    <!-- 覆盖度告警（★ 最重要：为什么还有模拟数据） -->
    <el-alert
      v-if="coverageItems.length"
      type="warning"
      :closable="false"
      class="card-gap"
      show-icon
    >
      <template #title>仍有 {{ coverageItems.length }} 项能力在用模拟数据（产物是假的）</template>
      <div class="coverage-list">
        <el-tag v-for="c in coverageItems" :key="c.capability" type="warning" effect="plain" size="small">
          {{ c.displayName || capabilityLabel(c.capability) }} ← {{ providerLabel(c.providerId) }}
        </el-tag>
      </div>
    </el-alert>
    <el-alert
      v-else-if="coverageLoaded"
      type="success"
      :closable="false"
      class="card-gap"
      show-icon
      title="全部生产类能力已由真实模型平台提供，无模拟数据回落"
    />

    <el-tabs v-model="tab">
      <!-- 当前路由 -->
      <el-tab-pane label="当前路由" name="current">
        <el-card shadow="never">
          <el-descriptions title="启动态 / 当前生效选型" :column="2" border>
            <el-descriptions-item label="启动平台">{{ providerLabel(current?.startupProvider || current?.provider) || '—' }}</el-descriptions-item>
            <el-descriptions-item label="可用平台白名单">
              <el-tag v-for="p in current?.availableProviders || []" :key="p" size="small" style="margin-right: 4px">
                {{ providerLabel(p) }}
              </el-tag>
            </el-descriptions-item>
          </el-descriptions>
          <el-table :data="currentRoutes" size="small" stripe style="margin-top: 12px">
            <el-table-column label="能力" width="200">
              <template #default="{ row }">{{ row.displayName || capabilityLabel(row.capability) }}</template>
            </el-table-column>
            <el-table-column label="当前平台" width="180">
              <template #default="{ row }">
                <el-tag :type="row.isMock ? 'warning' : 'success'" size="small">
                  {{ providerLabel(row.providerId) }}
                </el-tag>
              </template>
            </el-table-column>
            <el-table-column label="来源" width="120">
              <template #default="{ row }">
                <el-tag size="small" effect="plain" :type="row.overridden ? 'primary' : 'info'">
                  {{ row.overridden ? '人工选型' : '启动态' }}
                </el-tag>
              </template>
            </el-table-column>
            <template #empty><div class="empty-note">暂无路由信息</div></template>
          </el-table>
        </el-card>
      </el-tab-pane>

      <!-- 价格目录 -->
      <el-tab-pane label="价格目录" name="catalog">
        <el-row :gutter="16" class="card-gap">
          <el-col :span="6">
            <el-card shadow="never">
              <div class="mini-label">条目总数</div>
              <div class="mini-value">{{ catalog?.total ?? 0 }}</div>
            </el-card>
          </el-col>
          <el-col :span="6">
            <el-card shadow="never">
              <div class="mini-label">免费条目</div>
              <div class="mini-value">{{ catalog?.freeCount ?? 0 }}</div>
            </el-card>
          </el-col>
          <el-col :span="6">
            <el-card shadow="never">
              <div class="mini-label">可直连</div>
              <div class="mini-value">{{ catalog?.directCallableCount ?? 0 }}</div>
            </el-card>
          </el-col>
          <el-col :span="6">
            <el-card shadow="never">
              <div class="mini-label">缺来源标注</div>
              <div class="mini-value">{{ catalog?.missingSourceCount ?? 0 }}</div>
            </el-card>
          </el-col>
        </el-row>

        <el-collapse v-model="openCapabilities">
          <el-collapse-item
            v-for="(group, cap) in groupedCatalog"
            :key="cap"
            :name="cap"
          >
            <template #title>
              <b>{{ capabilityLabel(cap) }}</b>
              <el-tag size="small" style="margin-left: 8px">
                {{ group?.count ?? (group?.items?.length || 0) }} 个模型
              </el-tag>
              <el-tag v-if="group?.cheapest" type="success" size="small" style="margin-left: 6px">
                最省 {{ group.cheapest }}
              </el-tag>
              <el-tag v-if="group?.fastest" type="info" size="small" style="margin-left: 6px">
                最快 {{ group.fastest }}
              </el-tag>
            </template>
            <el-table :data="group?.items || []" size="small" stripe>
              <el-table-column label="模型" min-width="180">
                <template #default="{ row }">
                  <div>{{ row.modelName || row.modelId || '—' }}</div>
                  <div v-if="row.modelName && row.modelId" class="muted" style="font-size: 11px">
                    {{ row.modelId }}
                  </div>
                </template>
              </el-table-column>
              <el-table-column label="平台" width="120">
                <template #default="{ row }">{{ row.providerName || providerLabel(row.providerId) || '—' }}</template>
              </el-table-column>
              <el-table-column label="官方单价" width="150">
                <template #default="{ row }">
                  <span class="mono">{{ row.priceYuan ?? '—' }}</span>
                  <span class="muted" style="font-size: 11px"> {{ row.priceUnit || '' }}</span>
                </template>
              </el-table-column>
              <el-table-column label="折算成本/次" width="130">
                <template #default="{ row }">
                  <el-tag v-if="row.free" type="success" size="small">免费</el-tag>
                  <span v-else>{{ row.estCostYuanPerCall != null ? `¥${row.estCostYuanPerCall.toFixed(4)}` : '未知' }}</span>
                </template>
              </el-table-column>
              <el-table-column label="延迟" width="90">
                <template #default="{ row }">{{ row.estLatencySec != null ? `${row.estLatencySec}s` : '—' }}</template>
              </el-table-column>
              <el-table-column label="直连" width="90">
                <template #default="{ row }">
                  <el-tag :type="row.directCallable ? 'success' : 'info'" size="small">
                    {{ row.directCallable ? '可直连' : '需交接' }}
                  </el-tag>
                </template>
              </el-table-column>
              <el-table-column label="来源" width="80">
                <template #default="{ row }">
                  <el-link v-if="row.sourceUrl" :href="row.sourceUrl" target="_blank" type="primary" :underline="false">
                    溯源
                  </el-link>
                  <span v-else class="muted">—</span>
                </template>
              </el-table-column>
              <template #empty><div class="empty-note">该能力暂无价格记录</div></template>
            </el-table>
            <div v-if="group?.priceNotes?.length" class="price-notes">
              <div class="mini-label" style="margin-bottom: 4px">价格口径（为什么是这个价）</div>
              <div v-for="(n, i) in group.priceNotes" :key="i" class="note-line">· {{ n }}</div>
            </div>
          </el-collapse-item>
        </el-collapse>
      </el-tab-pane>

      <!-- 智能选型 -->
      <el-tab-pane label="智能选型" name="plan">
        <el-card shadow="never" class="card-gap">
          <el-form :inline="true">
            <el-form-item label="策略">
              <el-select v-model="strategy" style="width: 180px" @change="loadPlan">
                <el-option
                  v-for="s in strategies"
                  :key="s.name"
                  :label="s.displayName"
                  :value="s.name"
                >
                  <span>{{ s.displayName }}</span>
                  <span class="muted" style="float: right; font-size: 12px">{{ s.rule }}</span>
                </el-option>
              </el-select>
            </el-form-item>
            <el-form-item label="能力">
              <el-select v-model="capability" clearable placeholder="全部" style="width: 200px" @change="loadPlan">
                <el-option
                  v-for="(group, cap) in groupedCatalog"
                  :key="cap"
                  :label="capabilityLabel(cap)"
                  :value="cap"
                />
              </el-select>
            </el-form-item>
            <el-form-item>
              <el-button type="primary" @click="loadPlan">生成方案</el-button>
            </el-form-item>
          </el-form>

          <el-alert v-if="planError" type="error" :closable="false" show-icon>{{ planError }}</el-alert>
          <div v-else-if="plan">
            <el-descriptions :column="2" border>
              <el-descriptions-item label="能力">{{ capabilityLabel(plan.capability) }}</el-descriptions-item>
              <el-descriptions-item label="策略">{{ STRATEGY_LABELS[plan.strategy] || plan.strategy }}</el-descriptions-item>
              <el-descriptions-item label="选中" :span="2">
                <el-tag type="success">{{ plan.winner?.modelName || plan.winner?.modelId || '—' }}</el-tag>
                <span v-if="plan.winner?.providerName" class="muted" style="margin-left: 6px">
                  {{ plan.winner.providerName }}
                </span>
              </el-descriptions-item>
              <el-descriptions-item label="理由" :span="2">{{ plan.reason }}</el-descriptions-item>
            </el-descriptions>
          </div>
        </el-card>
      </el-tab-pane>

      <!-- 管理操作（仅 ADMIN） -->
      <el-tab-pane v-if="userStore.isAdmin" label="管理操作" name="admin">
        <el-card shadow="never" class="card-gap">
          <el-alert
            type="info"
            :closable="false"
            show-icon
            title="重置不是清空路由"
            description="清空路由会让产线退回「按 order 兜底」= 静默回落模拟数据。正确语义是回到启动时平台推导出的路由。"
            style="margin-bottom: 16px"
          />
          <el-space wrap>
            <el-button type="primary" :loading="applying" @click="applyStrategy">按当前策略应用</el-button>
            <el-button :loading="resetting" @click="resetRoutes">重置回启动态</el-button>
            <el-button :icon="Refresh" @click="load">刷新</el-button>
          </el-space>
        </el-card>

        <el-card shadow="never">
          <template #header>单能力连通性自检（真打一次最小请求）</template>
          <el-form :inline="true">
            <el-form-item label="平台">
              <el-select v-model="probeForm.providerId" style="width: 200px">
                <el-option
                  v-for="p in providerOptions"
                  :key="p"
                  :label="providerLabel(p)"
                  :value="p"
                />
              </el-select>
            </el-form-item>
            <el-form-item label="能力">
              <el-select v-model="probeForm.capability" filterable style="width: 220px">
                <el-option
                  v-for="(group, cap) in groupedCatalog"
                  :key="cap"
                  :label="capabilityLabel(cap)"
                  :value="cap"
                />
              </el-select>
            </el-form-item>
            <el-form-item>
              <el-button type="primary" :loading="probing" @click="doProbe">自检</el-button>
            </el-form-item>
          </el-form>
          <el-alert
            v-if="probeResult"
            :type="probeResult.ok ? 'success' : 'error'"
            :closable="false"
            show-icon
          >
            <template #title>{{ probeResult.ok ? '连通正常' : '连通失败' }}</template>
            {{ probeResult.message }}
          </el-alert>
        </el-card>
      </el-tab-pane>
    </el-tabs>
  </div>
</template>

<script setup>
import { ref, computed, onMounted } from 'vue'
import { ElMessage } from 'element-plus'
import { Refresh } from '@element-plus/icons-vue'
import { modelApi } from '@/api/model'
import { useUserStore } from '@/stores/user'
import PageHeader from '@/components/PageHeader.vue'
import { STRATEGY_LABELS, capabilityLabel, providerLabel } from '@/utils/constants'

const userStore = useUserStore()

const loading = ref(false)
const tab = ref('current')
const strategies = ref([])
const catalog = ref(null)
const coverage = ref(null)
const coverageLoaded = ref(false)
const current = ref(null)

const openCapabilities = ref([])
const strategy = ref('COST_FIRST')
const capability = ref('')
const plan = ref(null)
const planError = ref('')
const applying = ref(false)
const resetting = ref(false)
const probing = ref(false)
const probeForm = ref({ providerId: 'silflow', capability: 'ScriptGenerator' })
const probeResult = ref(null)

/** coverage 可能是 {mockCapabilities:{...}} 或 [{capability, providerId,...}] */
const coverageItems = computed(() => {
  const c = coverage.value
  if (!c) return []
  const src = c.mockCapabilities || c.items || c
  if (Array.isArray(src)) return src
  // Map 形态 {CapabilityName: providerId}
  return Object.entries(src).map(([capability, providerId]) => ({
    capability,
    providerId,
    displayName: capabilityLabel(capability),
  }))
})

const groupedCatalog = computed(() => catalog.value?.grouped || {})

/** 自检表单的平台候选：后端 catalog 已返回 providers（providerId 列表）。 */
const providerOptions = computed(() => catalog.value?.providers || [])

const currentRoutes = computed(() => {
  const c = current.value
  if (!c) return []
  const reg = c.routes || c.registrations || c.overrides || {}
  const overrides = c.overrides || {}
  const src = c.routes || reg
  if (Array.isArray(src)) return src
  return Object.entries(src).map(([capability, providerId]) => ({
    capability,
    displayName: capabilityLabel(capability),
    providerId: typeof providerId === 'string' ? providerId : providerId?.providerId,
    isMock: String(providerId).includes('mock'),
    overridden: Object.prototype.hasOwnProperty.call(overrides, capability),
  }))
})

async function load() {
  loading.value = true
  try {
    const tasks = [
      modelApi.strategies().then((d) => (strategies.value = d || [])),
      modelApi.catalog().then((d) => (catalog.value = d)),
      modelApi.current().then((d) => (current.value = d)).catch(() => {}),
      modelApi
        .coverage()
        .then((d) => {
          coverage.value = d
          coverageLoaded.value = true
        })
        .catch(() => (coverageLoaded.value = true)),
    ]
    await Promise.all(tasks)
    if (groupedCatalog.value && !openCapabilities.value.length) {
      openCapabilities.value = Object.keys(groupedCatalog.value).slice(0, 3)
    }
    await loadPlan()
  } finally {
    loading.value = false
  }
}

async function loadPlan() {
  planError.value = ''
  plan.value = null
  try {
    const data = await modelApi.plan({
      strategy: strategy.value,
      ...(capability.value ? { capability: capability.value } : {}),
    })
    plan.value = data
  } catch (e) {
    planError.value = e?.response?.data?.message || '生成方案失败'
  }
}

async function applyStrategy() {
  applying.value = true
  try {
    await modelApi.apply(strategy.value, capability.value || undefined)
    ElMessage.success('已应用选型')
    await load()
  } finally {
    applying.value = false
  }
}

async function resetRoutes() {
  resetting.value = true
  try {
    await modelApi.reset()
    ElMessage.success('已重置回启动态路由')
    await load()
  } finally {
    resetting.value = false
  }
}

async function doProbe() {
  probing.value = true
  probeResult.value = null
  try {
    const d = await modelApi.probe(probeForm.value.providerId, probeForm.value.capability)
    probeResult.value = { ok: d?.ok !== false, message: d?.message || JSON.stringify(d) }
  } catch (e) {
    probeResult.value = { ok: false, message: e?.response?.data?.message || '自检请求失败' }
  } finally {
    probing.value = false
  }
}

onMounted(load)
</script>

<style scoped>
.mini-label {
  font-size: 12px;
  color: #909399;
}
.mini-value {
  font-size: 22px;
  font-weight: 600;
  margin-top: 4px;
}
.coverage-list {
  display: flex;
  flex-wrap: wrap;
  gap: 6px;
  margin-top: 6px;
}
.price-notes {
  margin-top: 10px;
  padding: 8px 10px;
  background: var(--el-fill-color-light);
  border-radius: 4px;
}
.note-line {
  font-size: 12px;
  line-height: 1.7;
  color: var(--el-text-color-secondary);
}
</style>
