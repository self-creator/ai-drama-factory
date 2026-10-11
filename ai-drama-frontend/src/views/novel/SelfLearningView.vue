<template>
  <div class="page" v-loading="loading">
    <PageHeader
      title="自学习看板"
      subtitle="门槛校准 · 经验库升级候选 · 两周 0 误伤升硬门禁（机器只读盘，不改任何经验文件）"
    >
      <template #actions>
        <el-button :icon="Refresh" @click="load">刷新</el-button>
      </template>
    </PageHeader>

    <!-- 两周 0 误伤 → 升硬门禁观察（对应复盘方案 W2-4 的「WARN 两周观察」） -->
    <el-alert
      v-if="d?.hardGate?.hint"
      :type="d.hardGate.eligible ? 'success' : 'info'"
      :closable="false"
      show-icon
      class="mb"
    >
      <template #title>
        <b>硬门禁升级观察</b>（近 {{ d.hardGate.windowDays }} 天）· {{ d.hardGate.hint }}
      </template>
    </el-alert>

    <!-- 门槛指标 KPI -->
    <el-row :gutter="16" class="mb">
      <el-col :span="6">
        <el-card shadow="never" class="kpi-card">
          <div class="mini-label">gen 一次通过率</div>
          <div class="mini-value">{{ pct(d?.metrics?.genFirstPassRate) }}</div>
          <div class="mini-label">pass / 全镜</div>
        </el-card>
      </el-col>
      <el-col :span="6">
        <el-card shadow="never" class="kpi-card">
          <div class="mini-label">人判翻转率</div>
          <div class="mini-value">{{ pct(d?.metrics?.flipRate) }}</div>
          <div class="mini-label">(waive+flip_pass) / FAIL 镜</div>
        </el-card>
      </el-col>
      <el-col :span="6">
        <el-card shadow="never" class="kpi-card">
          <div class="mini-label">门禁误报率</div>
          <div class="mini-value" :class="{ 'fp-bad': d?.metrics?.fpAlert }">
            {{ pct(d?.metrics?.falsePositiveRate) }}
          </div>
          <div class="mini-label">阈值 {{ Math.round((d?.metrics?.fpAlertThreshold ?? 0.15) * 100) }}%</div>
        </el-card>
      </el-col>
      <el-col :span="6">
        <el-card shadow="never" class="kpi-card">
          <div class="mini-label">regen 判真率</div>
          <div class="mini-value">{{ pct(d?.metrics?.regenRate) }}</div>
          <div class="mini-label">regen / FAIL 镜</div>
        </el-card>
      </el-col>
    </el-row>

    <el-row :gutter="16" class="mb">
      <el-col :span="6">
        <el-card shadow="never" class="kpi-card">
          <div class="mini-label">升 [规律] 候选</div>
          <div class="mini-value">{{ d?.evolve?.upgradeCandidates ?? 0 }}</div>
          <div class="mini-label">跨源命中 ≥2</div>
        </el-card>
      </el-col>
      <el-col :span="6">
        <el-card shadow="never" class="kpi-card">
          <div class="mini-label">草稿区待过目</div>
          <div class="mini-value">{{ d?.evolve?.pendingEntries ?? 0 }}</div>
          <div class="mini-label">回注周期代理</div>
        </el-card>
      </el-col>
      <el-col :span="6">
        <el-card shadow="never" class="kpi-card">
          <div class="mini-label">验收单 / 镜</div>
          <div class="mini-value">{{ d?.metrics?.sheets ?? 0 }} / {{ d?.metrics?.shots ?? 0 }}</div>
          <div class="mini-label">pass {{ d?.metrics?.pass ?? 0 }} · fail {{ d?.metrics?.fail ?? 0 }}</div>
        </el-card>
      </el-col>
      <el-col :span="6">
        <el-card shadow="never" class="kpi-card">
          <div class="mini-label">翻转留痕</div>
          <div class="mini-value">{{ d?.flips?.waive ?? 0 }}</div>
          <div class="mini-label">waive {{ d?.flips?.waive ?? 0 }} · 误报 {{ d?.flips?.falsePositive ?? 0 }}</div>
        </el-card>
      </el-col>
    </el-row>

    <!-- 误报率超标告警 -->
    <el-alert
      v-if="d?.metrics?.fpAlert"
      type="error"
      :closable="false"
      show-icon
      class="mb"
      title="门禁误报率超阈值"
    >
      误报率超 {{ Math.round((d.metrics.fpAlertThreshold ?? 0.15) * 100) }}%：按复盘方案把对应判据降级 WARN 并回注经验库（误报与没牙一样有害）。
    </el-alert>

    <!-- 验收单明细 -->
    <el-card shadow="never" class="mb">
      <template #header>
        <div class="card-header">
          <span>验收单明细</span>
          <el-tag size="small" type="info">{{ d?.sheets?.length ?? 0 }} 份</el-tag>
        </div>
      </template>
      <el-table :data="d?.sheets || []" size="small" stripe>
        <el-table-column prop="project" label="项目" min-width="200" show-overflow-tooltip />
        <el-table-column prop="shots" label="镜数" width="80" />
        <el-table-column label="pass" width="80">
          <template #default="{ row }"><span class="ok">{{ row.pass }}</span></template>
        </el-table-column>
        <el-table-column label="fail" width="80">
          <template #default="{ row }"><span :class="{ bad: row.fail > 0 }">{{ row.fail }}</span></template>
        </el-table-column>
        <el-table-column prop="skip" label="skip" width="80" />
        <template #empty><div class="empty-note">暂无验收单（出片验收后自动出现）</div></template>
      </el-table>
    </el-card>

    <!-- digest 签名 Top -->
    <el-card shadow="never" class="mb">
      <template #header>
        <div class="card-header">
          <span>digest 签名 Top（自进化进料热度）</span>
          <span class="hint">升 [规律] 需 evolve propose 出 diff、人确认回注——机器不改经验文件</span>
        </div>
      </template>
      <el-table :data="d?.evolve?.digestTop || []" size="small" stripe>
        <el-table-column prop="signature" label="签名" min-width="180" show-overflow-tooltip />
        <el-table-column label="跨源" width="70">
          <template #default="{ row }">
            <el-tag :type="row.count >= 2 ? 'success' : 'info'" size="small">{{ row.count }}</el-tag>
          </template>
        </el-table-column>
        <el-table-column label="层" width="120">
          <template #default="{ row }">{{ (row.layers || []).join(',') }}</template>
        </el-table-column>
        <el-table-column label="最近命中" min-width="300" show-overflow-tooltip>
          <template #default="{ row }">{{ row.last }}</template>
        </el-table-column>
        <template #empty><div class="empty-note">暂无 digest 进料（跑一次 shotlang --store 后出现）</div></template>
      </el-table>
    </el-card>

    <!-- 口径说明 -->
    <el-card shadow="never">
      <template #header>指标口径（没定义的数字不上看板）</template>
      <table class="def-table">
        <tr><th>指标</th><th>定义</th><th>数据源</th></tr>
        <tr><td>gen 一次通过率</td><td>Σ 首次验收即 pass 镜 / Σ 被验收镜</td><td>各项目 分镜验收单.json</td></tr>
        <tr><td>人判翻转率</td><td>Σ(waive+flip_pass) / Σ(FAIL 镜)</td><td>_flips.jsonl</td></tr>
        <tr><td>门禁误报率</td><td>Σ(waive 且 reason 含「误报」) / Σ(FAIL 镜)</td><td>_flips.jsonl + 验收单</td></tr>
        <tr><td>两周 0 误伤</td><td>近 14 天翻转留痕 &gt; 0 且「误报」= 0 → 可升硬门禁</td><td>_flips.jsonl（at 时间）</td></tr>
      </table>
      <div class="hint" style="margin-top: 8px">
        生成时间：{{ d?.generatedAt || '—' }} · 数据由后端直读项目落盘目录，不依赖 python 环境
      </div>
    </el-card>
  </div>
</template>

<script setup>
import { ref, onMounted } from 'vue'
import { Refresh } from '@element-plus/icons-vue'
import { novelDirectApi } from '@/api/novelDirect'
import PageHeader from '@/components/PageHeader.vue'

const loading = ref(false)
const d = ref(null)

function pct(x) {
  return x == null ? '—' : `${(x * 100).toFixed(1)}%`
}

async function load() {
  loading.value = true
  try {
    d.value = await novelDirectApi.selfLearning()
  } catch (e) {
    // 错误已由 http 层弹出
    d.value = null
  } finally {
    loading.value = false
  }
}

onMounted(load)
</script>

<style scoped>
.card-header {
  display: flex;
  align-items: center;
  justify-content: space-between;
}
.mb {
  margin-bottom: 16px;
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
.kpi-card {
  height: 100%;
}
.ok {
  color: #67c23a;
}
.bad {
  color: #f56c6c;
  font-weight: 600;
}
.fp-bad {
  color: #f56c6c;
}
.hint {
  font-size: 12px;
  color: #909399;
}
.empty-note {
  padding: 16px 0;
  color: #909399;
  font-size: 13px;
}
.def-table {
  width: 100%;
  border-collapse: collapse;
  font-size: 13px;
}
.def-table th,
.def-table td {
  border: 1px solid #e2e4e8;
  padding: 6px 10px;
  text-align: left;
}
.def-table th {
  background: #f0f2f5;
}
</style>
