<template>
  <div class="model-config">
    <!-- 批量策略：影响全部能力 -->
    <el-card shadow="never" class="block">
      <div class="bar">
        <span class="bar-label">批量策略</span>
        <el-select v-model="strategy" size="small" style="width: 220px">
          <el-option v-for="s in strategies" :key="s.name" :label="s.displayName" :value="s.name" />
        </el-select>
        <el-button size="small" type="primary" :loading="applying" @click="applyStrategy">
          按策略应用到全部
        </el-button>
        <el-button size="small" :loading="resetting" @click="resetAll">全部恢复默认</el-button>
        <el-button size="small" :icon="Refresh" :loading="loading" @click="load">刷新</el-button>
        <span class="bar-gap" />
        <span class="hint">启动平台：<b>{{ providerLabel(current?.startupProvider) || '—' }}</b></span>
        <span class="hint">手动覆盖：<b>{{ overrideCount }}</b> 项</span>
        <span class="hint">可用白名单：<b>{{ (current?.allowedProviders || []).map(providerLabel).join(' / ') || '（空）' }}</b></span>
      </div>
      <div v-if="strategyRule" class="rule">策略规则：{{ strategyRule }}</div>
    </el-card>

    <!-- 诚实披露：这里的改动不落盘 -->
    <el-alert type="warning" :closable="false" show-icon class="block">
      <template #title>手动切换立即生效，但<b>重启后回到启动态</b></template>
      改动只作用于当前进程的内存路由，不写数据库。重启后端会回到
      <code>--drama.model.provider</code> 推导出的启动态路由（当前：<b>{{ providerLabel(current?.startupProvider) || '—' }}</b>）。
      要做成长期配置就改启动参数，不要指望在这里点完之后一直有效。
    </el-alert>

    <!-- 逐能力配置 -->
    <el-card shadow="never" class="block" v-loading="loading">
      <el-table :data="rows" size="small" stripe>
        <el-table-column label="能力" min-width="180">
          <template #default="{ row }">
            <!-- 只显示中文名；英文能力键（如 ScriptGenerator）放 tooltip，排查日志时仍可查 -->
            <div class="cap-name" :title="row.capability">{{ row.capabilityName }}</div>
          </template>
        </el-table-column>

        <el-table-column label="当前生效" min-width="180">
          <template #default="{ row }">
            <el-tag :type="tagType(row.active)" size="small" effect="plain">
              {{ providerLabel(row.active) || '无' }}
            </el-tag>
            <el-tag v-if="row.overridden" class="ml4" size="small" type="warning" effect="plain">
              手动指定
            </el-tag>
            <el-tag v-if="row.mock" class="ml4" size="small" type="danger" effect="plain">
              模拟数据
            </el-tag>
          </template>
        </el-table-column>

        <el-table-column label="切换到" width="200">
          <template #default="{ row }">
            <el-select v-model="row.pick" size="small" style="width: 100%">
              <el-option v-for="p in row.providers" :key="p" :label="providerLabel(p)" :value="p" />
            </el-select>
          </template>
        </el-table-column>

        <el-table-column label="操作" width="240" fixed="right">
          <template #default="{ row }">
            <el-button
              size="small"
              type="primary"
              plain
              :disabled="row.pick === row.active"
              :loading="row.switching"
              @click="switchTo(row)"
            >切换</el-button>
            <el-button size="small" :loading="row.probing" @click="test(row)">测试</el-button>
            <el-button size="small" :disabled="!row.overridden" @click="revert(row)">恢复默认</el-button>
          </template>
        </el-table-column>

        <el-table-column label="测试结论" min-width="320">
          <template #default="{ row }">
            <div v-if="!row.probe" class="muted">未测试</div>
            <div v-else>
              <el-tag :type="row.probe.ok ? 'success' : 'danger'" size="small" effect="plain">
                {{ row.probe.ok ? '可用' : '不可用' }}
              </el-tag>
              <el-tag
                v-if="row.probe.weak"
                class="ml4"
                size="small"
                type="info"
                effect="plain"
              >弱结论</el-tag>
              <span class="probe-for">（探的是 {{ providerLabel(row.probe.probedProviderId || row.probe.providerId) }}）</span>
              <div class="probe-msg">{{ row.probe.message }}</div>
              <div v-if="row.probe.detail" class="probe-detail">{{ row.probe.detail }}</div>
            </div>
          </template>
        </el-table-column>

        <template #empty><div class="empty-note">没有已注册的能力</div></template>
      </el-table>
    </el-card>

    <!-- 已装载的平台一览 -->
    <el-card shadow="never" class="block">
      <div class="legend-title">本进程已装载的模型平台</div>
      <div class="legend">
        <el-tag
          v-for="p in allProviders"
          :key="p"
          class="ml4"
          size="small"
          :type="tagType(p)"
          effect="plain"
        >{{ providerLabel(p) }}</el-tag>
      </div>
      <div class="legend-note">
        颜色：<span class="dot danger" />模拟数据（产出是假的） ·
        <span class="dot warning" />本地免密能力 ·
        <span class="dot success" />外部真实模型平台
      </div>
    </el-card>
  </div>
</template>

<script setup>
import { ref, computed, onMounted } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { Refresh } from '@element-plus/icons-vue'
import { modelApi } from '@/api/model'
import { providerLabel, isMockProvider } from '@/utils/constants'

const loading = ref(false)
const applying = ref(false)
const resetting = ref(false)
const strategy = ref('BALANCED')
const strategies = ref([])
const current = ref(null)
const rows = ref([])
const overrideCount = ref(0)

const strategyRule = computed(
  () => strategies.value.find((s) => s.name === strategy.value)?.rule || '',
)

/** 所有候选平台的并集，用于底部图例。 */
const allProviders = computed(() => {
  const set = new Set()
  rows.value.forEach((r) => (r.providers || []).forEach((p) => set.add(p)))
  return [...set].sort()
})

function tagType(pid) {
  if (!pid) return 'info'
  if (isMockProvider(pid)) return 'danger'
  if (String(pid).startsWith('local')) return 'warning'
  return 'success'
}

/**
 * 用后端返回的路由重建表格行。
 *
 * probe 结果按能力保留：切换 provider 后 pick 没变，上次的测试结论仍然指向同一个对象，
 * 直接清掉会让用户"点完切换就看不到刚才测的结果"。
 */
function rebuild(cur) {
  const prev = new Map(rows.value.map((r) => [r.capability, r.probe]))
  rows.value = (cur?.routes || []).map((r) => ({
    ...r,
    pick: r.active,
    probe: prev.get(r.capability) || null,
    switching: false,
    probing: false,
  }))
  overrideCount.value = cur?.overrideCount ?? 0
}

async function load() {
  loading.value = true
  try {
    const [cur, st] = await Promise.all([
      modelApi.current(),
      modelApi.strategies().catch(() => []),
    ])
    current.value = cur
    strategies.value = st || []
    rebuild(cur)
  } catch (e) {
    ElMessage.error('读取模型路由失败：' + (e?.message || e))
  } finally {
    loading.value = false
  }
}

/** 应用后端返回的新路由，避免多一次往返。 */
function acceptRoutes(d) {
  if (d?.effectiveRoutes) {
    current.value = d.effectiveRoutes
    rebuild(d.effectiveRoutes)
    return true
  }
  return false
}

async function switchTo(row) {
  row.switching = true
  try {
    const d = await modelApi.override(row.capability, row.pick)
    if (d?.ok === false) {
      ElMessage.error(d.message || '切换未生效')
      return
    }
    // 切到 mock 是危险操作（产线从此产假数据），提示用警告色而不是成功色
    if (d?.mock) {
      ElMessage.warning(d.message || '已切到 mock')
    } else {
      ElMessage.success(d.message || '已切换')
    }
    if (!acceptRoutes(d)) await load()
  } catch (e) {
    ElMessage.error('切换失败：' + (e?.message || e))
  } finally {
    row.switching = false
  }
}

async function test(row) {
  row.probing = true
  try {
    const d = await modelApi.probe(row.pick, row.capability)
    row.probe = d || { ok: false, message: '后端没有返回结论' }
    if (d?.ok) {
      ElMessage.success('自检通过')
    } else {
      ElMessage.warning(d?.message || '自检未通过')
    }
  } catch (e) {
    row.probe = { ok: false, message: '请求失败：' + (e?.message || e), probedProviderId: row.pick }
    ElMessage.error('自检请求失败')
  } finally {
    row.probing = false
  }
}

async function revert(row) {
  try {
    const d = await modelApi.revokeOverride(row.capability)
    if (d?.ok === false) {
      ElMessage.info(d.message || '无需撤销')
    } else {
      ElMessage.success(d.message || '已恢复默认')
    }
    if (!acceptRoutes(d)) await load()
  } catch (e) {
    ElMessage.error('恢复失败：' + (e?.message || e))
  }
}

async function applyStrategy() {
  applying.value = true
  try {
    const d = await modelApi.apply(strategy.value)
    const n = d?.appliedCount ?? 0
    ElMessage.success(`已按「${d?.strategyName || strategy.value}」应用 ${n} 项路由`)
    if (!acceptRoutes(d)) await load()
  } catch (e) {
    ElMessage.error('应用失败：' + (e?.message || e))
  } finally {
    applying.value = false
  }
}

async function resetAll() {
  try {
    await ElMessageBox.confirm(
      '将清除全部手动覆盖，路由退回启动态。注意：这是退回启动 provider，不是清空路由（清空会让路径静默回落 mock）。',
      '全部恢复默认',
      { type: 'warning', confirmButtonText: '确认恢复', cancelButtonText: '取消' },
    )
  } catch {
    return
  }
  resetting.value = true
  try {
    const d = await modelApi.reset()
    ElMessage.success(`已清除 ${d?.clearedCount ?? 0} 项覆盖`)
    if (!acceptRoutes(d)) await load()
  } catch (e) {
    ElMessage.error('重置失败：' + (e?.message || e))
  } finally {
    resetting.value = false
  }
}

onMounted(load)
</script>

<style scoped>
.block {
  margin-bottom: 12px;
}

.bar {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}

.bar-label {
  font-size: 13px;
  color: var(--el-text-color-regular);
}

.bar-gap {
  flex: 1;
}

.hint {
  font-size: 12px;
  color: var(--el-text-color-secondary);
}

.rule {
  margin-top: 8px;
  font-size: 12px;
  color: var(--el-text-color-secondary);
}

.cap-name {
  font-size: 13px;
}

.ml4 {
  margin-left: 4px;
}

.muted {
  color: var(--el-text-color-secondary);
  font-size: 12px;
}

.probe-for {
  margin-left: 6px;
  font-size: 11px;
  color: var(--el-text-color-secondary);
}

.probe-msg {
  margin-top: 4px;
  font-size: 12px;
  line-height: 1.5;
  word-break: break-all;
}

.probe-detail {
  margin-top: 2px;
  font-size: 11px;
  color: var(--el-text-color-secondary);
  word-break: break-all;
}

.legend-title {
  font-size: 13px;
  margin-bottom: 6px;
}

.legend-note {
  margin-top: 8px;
  font-size: 12px;
  color: var(--el-text-color-secondary);
}

.dot {
  display: inline-block;
  width: 8px;
  height: 8px;
  border-radius: 50%;
  vertical-align: middle;
}

.dot.danger {
  background: var(--el-color-danger);
}

.dot.warning {
  background: var(--el-color-warning);
}

.dot.success {
  background: var(--el-color-success);
}
</style>
