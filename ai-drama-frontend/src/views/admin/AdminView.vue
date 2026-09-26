<template>
  <div class="page" v-loading="loading">
    <PageHeader title="管理后台" subtitle="用户 / 套餐 / 费率 / 团队 / 模型路由 / 内核健康 —— 整个类每个接口都先做角色校验">
      <template #actions>
        <el-button :icon="Refresh" @click="loadAll">刷新</el-button>
        <el-button type="warning" :icon="RefreshRight" :loading="reloading" @click="reloadPlugins">热重载插件</el-button>
      </template>
    </PageHeader>

    <el-tabs v-model="tab">
      <!-- 总览 -->
      <el-tab-pane label="系统总览" name="overview">
        <el-row :gutter="12" class="stat-row">
          <el-col :span="6">
            <el-card shadow="never" class="stat-card">
              <div class="stat-label">用户</div>
              <div class="stat-value">{{ overview?.users?.total ?? '—' }}</div>
              <div class="stat-sub">启用 {{ overview?.users?.enabled ?? 0 }}</div>
            </el-card>
          </el-col>
          <el-col :span="6">
            <el-card shadow="never" class="stat-card">
              <div class="stat-label">剧目</div>
              <div class="stat-value">{{ overview?.projects?.total ?? '—' }}</div>
              <div class="stat-sub">消耗 {{ fmtNum(overview?.projects?.creditsConsumed) }} 积分</div>
            </el-card>
          </el-col>
          <el-col :span="6">
            <el-card shadow="never" class="stat-card">
              <div class="stat-label">分发记录</div>
              <div class="stat-value">{{ overview?.distributions?.total ?? '—' }}</div>
              <div class="stat-sub">团队 {{ overview?.teams ?? 0 }} 个</div>
            </el-card>
          </el-col>
          <el-col :span="6">
            <el-card shadow="never" class="stat-card">
              <div class="stat-label">计费</div>
              <div class="stat-value">{{ overview?.billing?.plans ?? '—' }}</div>
              <div class="stat-sub">
                生效订阅 {{ overview?.billing?.activeSubscriptions ?? 0 }} · 扣费 {{ overview?.billing?.stageCharges ?? 0 }}
              </div>
            </el-card>
          </el-col>
        </el-row>

        <el-row :gutter="16">
          <el-col :span="8">
            <el-card shadow="never" class="block">
              <template #header><span>剧目状态分布</span></template>
              <div v-for="(v, k) in overview?.projects?.byStatus || {}" :key="k" class="kv-row">
                <el-tag size="small" :type="statusTag(k)" effect="plain">{{ k }}</el-tag>
                <span>{{ v }}</span>
              </div>
              <el-empty v-if="!Object.keys(overview?.projects?.byStatus || {}).length" description="暂无剧目" :image-size="60" />
            </el-card>
          </el-col>
          <el-col :span="16">
            <el-card shadow="never" class="block">
              <template #header><span>内核健康</span></template>
              <el-descriptions :column="3" border size="small">
                <el-descriptions-item label="需求单元">{{ health?.registry?.units ?? '—' }}</el-descriptions-item>
                <el-descriptions-item label="需求能力">{{ health?.registry?.requiredCapabilities ?? '—' }}</el-descriptions-item>
                <el-descriptions-item label="活跃单元">{{ health?.registry?.activeUnits ?? '—' }}</el-descriptions-item>
              </el-descriptions>
              <div class="sub-title">能力路由</div>
              <el-table :data="registeredRows" size="small" stripe max-height="260">
                <el-table-column label="能力" width="200">
                  <template #default="{ row }">{{ capabilityLabel(row.capability) }}</template>
                </el-table-column>
                <el-table-column label="已注册提供方" min-width="240">
                  <template #default="{ row }">
                    <el-tag
                      v-for="p in row.providers || []"
                      :key="p"
                      size="small"
                      effect="plain"
                      style="margin-right: 4px"
                    >{{ providerLabel(p) }}</el-tag>
                    <span v-if="!(row.providers || []).length" class="muted">无</span>
                  </template>
                </el-table-column>
                <el-table-column label="状态" width="100">
                  <template #default="{ row }">
                    <el-tag size="small" :type="row.providers.length ? 'success' : 'danger'">
                      {{ row.providers.length ? '就绪' : '缺失' }}
                    </el-tag>
                  </template>
                </el-table-column>
              </el-table>
            </el-card>
          </el-col>
        </el-row>

        <el-card shadow="never" class="block">
          <template #header>
            <div class="card-head">
              <span>Mock 覆盖度披露</span>
              <el-tag type="warning" effect="plain" size="small">这些环节目前仍是假的</el-tag>
            </div>
          </template>
          <div v-if="mockRows.length" class="tag-cloud">
            <el-tag v-for="m in mockRows" :key="m" type="warning" effect="light">{{ m }}</el-tag>
          </div>
          <div v-else class="empty-note">没有模拟数据覆盖，全部能力都有真实实现</div>
          <el-divider />
          <div class="sub-title">已加载插件</div>
          <el-table :data="pluginRows" size="small" stripe>
            <el-table-column prop="id" label="插件 ID" min-width="220" show-overflow-tooltip />
            <el-table-column prop="version" label="版本" width="110" />
            <el-table-column prop="state" label="状态" width="110">
              <template #default="{ row }">
                <el-tag size="small" :type="String(row.state).includes('START') ? 'success' : 'info'">
                  {{ row.state }}
                </el-tag>
              </template>
            </el-table-column>
            <el-table-column prop="provider" label="提供方" min-width="160" show-overflow-tooltip />
            <template #empty><div class="empty-note">暂无插件信息</div></template>
          </el-table>
        </el-card>
      </el-tab-pane>

      <!-- 用户 -->
      <el-tab-pane label="用户管理" name="users">
        <el-card shadow="never">
          <div class="filter-row">
            <el-input v-model="userQuery.q" placeholder="搜索用户名/显示名" style="width: 220px" clearable @change="loadUsers" />
            <el-select v-model="userQuery.role" placeholder="全部角色" style="width: 140px" clearable @change="loadUsers">
              <el-option v-for="r in roleKeys" :key="r" :label="ROLES[r]" :value="r" />
            </el-select>
            <el-button type="primary" :icon="Plus" @click="openUserDialog()">新建用户</el-button>
          </div>
          <el-table :data="users" size="small" stripe>
            <el-table-column prop="username" label="用户名" min-width="120" />
            <el-table-column prop="displayName" label="显示名" min-width="120" />
            <el-table-column label="角色" width="150">
              <template #default="{ row }">
                <el-select
                  :model-value="row.role"
                  size="small"
                  @change="(v) => changeRole(row, v)"
                >
                  <el-option v-for="r in roleKeys" :key="r" :label="ROLES[r]" :value="r" />
                </el-select>
              </template>
            </el-table-column>
            <el-table-column label="积分" width="110">
              <template #default="{ row }">{{ fmtNum(row.credits) }}</template>
            </el-table-column>
            <el-table-column label="启用" width="80">
              <template #default="{ row }">
                <el-switch :model-value="row.enabled" @change="(v) => toggleEnabled(row, v)" />
              </template>
            </el-table-column>
            <el-table-column prop="teamId" label="团队" width="130" show-overflow-tooltip>
              <template #default="{ row }"><span class="mono">{{ row.teamId || '—' }}</span></template>
            </el-table-column>
            <el-table-column label="操作" width="230" fixed="right">
              <template #default="{ row }">
                <el-button size="small" @click="openGrant(row)">发积分</el-button>
                <el-button size="small" @click="openReset(row)">重置密码</el-button>
                <el-button size="small" type="danger" plain @click="removeUser(row)">删除</el-button>
              </template>
            </el-table-column>
            <template #empty><div class="empty-note">暂无用户</div></template>
          </el-table>
        </el-card>
      </el-tab-pane>

      <!-- 套餐 -->
      <el-tab-pane label="套餐管理" name="plans">
        <el-card shadow="never">
          <div class="filter-row">
            <el-button type="primary" :icon="Plus" @click="openPlanDialog()">新建/更新套餐</el-button>
            <span class="hint">按 code 幂等 upsert：同 code 再提交即为更新</span>
          </div>
          <el-table :data="adminPlans" size="small" stripe>
            <el-table-column prop="code" label="code" width="130" />
            <el-table-column prop="name" label="名称" min-width="140" />
            <el-table-column label="价格" width="110">
              <template #default="{ row }">{{ centsToYuan(row.priceCents) }}</template>
            </el-table-column>
            <el-table-column prop="cycle" label="周期" width="100" />
            <el-table-column label="月赠积分" width="110">
              <template #default="{ row }">{{ fmtNum(row.monthlyCredits) }}</template>
            </el-table-column>
            <el-table-column prop="maxProjects" label="项目上限" width="100" />
            <el-table-column prop="maxSeats" label="席位" width="80" />
            <el-table-column label="团队" width="80">
              <template #default="{ row }">
                <el-tag v-if="row.forTeam" size="small" effect="plain">是</el-tag>
                <span v-else>—</span>
              </template>
            </el-table-column>
            <el-table-column label="状态" width="90">
              <template #default="{ row }">
                <el-tag size="small" :type="row.enabled ? 'success' : 'info'">
                  {{ row.enabled ? '上架' : '下架' }}
                </el-tag>
              </template>
            </el-table-column>
            <el-table-column label="操作" width="120" fixed="right">
              <template #default="{ row }">
                <el-button size="small" @click="openPlanDialog(row)">编辑</el-button>
                <el-button size="small" type="danger" plain @click="removePlan(row)">删除</el-button>
              </template>
            </el-table-column>
            <template #empty><div class="empty-note">暂无套餐</div></template>
          </el-table>
        </el-card>
      </el-tab-pane>

      <!-- 费率 -->
      <el-tab-pane label="供应商费率" name="rates">
        <el-card shadow="never">
          <div class="filter-row">
            <el-button type="primary" :icon="Plus" @click="openRateDialog()">新建/更新费率</el-button>
            <span class="hint">平台 + 能力 组合唯一</span>
          </div>
          <el-table :data="rates" size="small" stripe>
            <el-table-column label="平台" min-width="150">
              <template #default="{ row }">{{ providerLabel(row.providerId) }}</template>
            </el-table-column>
            <el-table-column label="能力" min-width="170">
              <template #default="{ row }">{{ capabilityLabel(row.capability) }}</template>
            </el-table-column>
            <el-table-column label="成本(分)" width="100">
              <template #default="{ row }">{{ row.costCentsPerCall }}</template>
            </el-table-column>
            <el-table-column label="积分/次" width="100">
              <template #default="{ row }">{{ row.creditsPerCall }}</template>
            </el-table-column>
            <el-table-column label="分成比例" width="120">
              <template #default="{ row }">{{ (row.shareRatioBp / 100).toFixed(2) }}%</template>
            </el-table-column>
            <el-table-column prop="notes" label="备注" min-width="160" show-overflow-tooltip />
            <el-table-column label="操作" width="120" fixed="right">
              <template #default="{ row }">
                <el-button size="small" @click="openRateDialog(row)">编辑</el-button>
                <el-button size="small" type="danger" plain @click="removeRate(row)">删除</el-button>
              </template>
            </el-table-column>
            <template #empty><div class="empty-note">暂无费率</div></template>
          </el-table>
        </el-card>
      </el-tab-pane>

      <!-- 团队 -->
      <el-tab-pane label="团队管理" name="teams">
        <el-card shadow="never">
          <el-table :data="adminTeams" size="small" stripe>
            <el-table-column prop="name" label="团队名" min-width="150" />
            <el-table-column prop="inviteCode" label="邀请码" width="120">
              <template #default="{ row }"><span class="mono">{{ row.inviteCode }}</span></template>
            </el-table-column>
            <el-table-column label="成员数" width="90">
              <template #default="{ row }">{{ row.memberCount }}</template>
            </el-table-column>
            <el-table-column label="团队积分" width="110">
              <template #default="{ row }">{{ fmtNum(row.credits) }}</template>
            </el-table-column>
            <el-table-column label="状态" width="90">
              <template #default="{ row }">
                <el-tag size="small" :type="row.enabled ? 'success' : 'danger'">
                  {{ row.enabled ? '启用' : '停用' }}
                </el-tag>
              </template>
            </el-table-column>
            <el-table-column label="创建时间" width="170">
              <template #default="{ row }">{{ formatTime(row.createdAt) }}</template>
            </el-table-column>
            <el-table-column label="操作" width="110" fixed="right">
              <template #default="{ row }">
                <el-button size="small" @click="toggleTeam(row)">
                  {{ row.enabled ? '停用' : '启用' }}
                </el-button>
              </template>
            </el-table-column>
            <template #empty><div class="empty-note">暂无团队</div></template>
          </el-table>
        </el-card>
      </el-tab-pane>

      <!-- 模型配置：手动指定每个能力走哪个 provider + 连通性自检 -->
      <el-tab-pane label="模型配置" name="model">
        <ModelConfigPanel />
      </el-tab-pane>
    </el-tabs>

    <!-- 用户弹窗 -->
    <el-dialog v-model="userDialog" title="新建用户" width="440px">
      <el-form ref="userRef" :model="userForm" :rules="userRules" label-width="100px">
        <el-form-item label="用户名" prop="username">
          <el-input v-model="userForm.username" />
        </el-form-item>
        <el-form-item label="显示名">
          <el-input v-model="userForm.displayName" />
        </el-form-item>
        <el-form-item label="密码" prop="password">
          <el-input v-model="userForm.password" type="password" show-password placeholder="至少 6 位" />
        </el-form-item>
        <el-form-item label="角色">
          <el-select v-model="userForm.role" style="width: 100%">
            <el-option v-for="r in roleKeys" :key="r" :label="ROLES[r]" :value="r" />
          </el-select>
        </el-form-item>
        <el-form-item label="初始积分">
          <el-input-number v-model="userForm.credits" :min="0" :step="1000" style="width: 100%" />
        </el-form-item>
      </el-form>
      <el-alert
        type="info"
        :closable="false"
        show-icon
        title="初始积分走 ADMIN_GRANT 流水发放，不会绕过账本"
      />
      <template #footer>
        <el-button @click="userDialog = false">取消</el-button>
        <el-button type="primary" :loading="submitting" @click="submitUser">创建</el-button>
      </template>
    </el-dialog>

    <!-- 发积分 -->
    <el-dialog v-model="grantDialog" :title="`给 ${grantTarget?.displayName || grantTarget?.username} 发放积分`" width="400px">
      <el-form label-width="90px">
        <el-form-item label="积分数">
          <el-input-number v-model="grantAmount" :min="1" :step="1000" style="width: 100%" />
        </el-form-item>
        <el-form-item label="备注">
          <el-input v-model="grantMemo" placeholder="可选" />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="grantDialog = false">取消</el-button>
        <el-button type="primary" :loading="submitting" @click="submitGrant">发放</el-button>
      </template>
    </el-dialog>

    <!-- 重置密码 -->
    <el-dialog v-model="resetDialog" :title="`重置 ${resetTarget?.username} 的密码`" width="400px">
      <el-form label-width="90px">
        <el-form-item label="新密码">
          <el-input v-model="resetPassword" type="password" show-password placeholder="至少 6 位" />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="resetDialog = false">取消</el-button>
        <el-button type="primary" :loading="submitting" @click="submitReset">重置</el-button>
      </template>
    </el-dialog>

    <!-- 套餐弹窗 -->
    <el-dialog v-model="planDialog" title="套餐配置" width="480px">
      <el-form ref="planRef" :model="planForm" :rules="planRules" label-width="110px">
        <el-form-item label="code" prop="code">
          <el-input v-model="planForm.code" :disabled="!!planForm.id" placeholder="唯一编码，如 PRO_MONTHLY" />
        </el-form-item>
        <el-form-item label="名称">
          <el-input v-model="planForm.name" />
        </el-form-item>
        <el-form-item label="价格(分)">
          <el-input-number v-model="planForm.priceCents" :min="0" :step="100" style="width: 100%" />
        </el-form-item>
        <el-form-item label="周期">
          <el-select v-model="planForm.cycle" style="width: 100%">
            <el-option label="月" value="MONTHLY" />
            <el-option label="季" value="QUARTERLY" />
            <el-option label="年" value="YEARLY" />
          </el-select>
        </el-form-item>
        <el-form-item label="月赠积分">
          <el-input-number v-model="planForm.monthlyCredits" :min="0" :step="1000" style="width: 100%" />
        </el-form-item>
        <el-form-item label="项目上限">
          <el-input-number v-model="planForm.maxProjects" :min="0" style="width: 100%" />
        </el-form-item>
        <el-form-item label="席位数">
          <el-input-number v-model="planForm.maxSeats" :min="0" style="width: 100%" />
        </el-form-item>
        <el-form-item label="团队套餐">
          <el-switch v-model="planForm.forTeam" />
        </el-form-item>
        <el-form-item label="上架">
          <el-switch v-model="planForm.enabled" />
        </el-form-item>
        <el-form-item label="特性">
          <el-input v-model="planForm.features" placeholder="逗号分隔，如 4K 导出,去水印" />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="planDialog = false">取消</el-button>
        <el-button type="primary" :loading="submitting" @click="submitPlan">保存</el-button>
      </template>
    </el-dialog>

    <!-- 费率弹窗 -->
    <el-dialog v-model="rateDialog" title="平台费率" width="480px">
      <el-form ref="rateRef" :model="rateForm" :rules="rateRules" label-width="120px">
        <el-form-item label="平台" prop="providerId">
          <!-- 可从已注册平台里选（显示中文名），也允许手打未注册的 id；选中后写回的仍是原始 id -->
          <el-select
            v-model="rateForm.providerId"
            :disabled="!!rateForm.id"
            filterable
            allow-create
            default-first-option
            style="width: 100%"
            placeholder="选择或输入平台标识"
          >
            <el-option
              v-for="p in allRegisteredProviders"
              :key="p"
              :label="providerLabel(p)"
              :value="p"
            />
          </el-select>
        </el-form-item>
        <el-form-item label="能力" prop="capability">
          <el-select
            v-model="rateForm.capability"
            :disabled="!!rateForm.id"
            filterable
            allow-create
            default-first-option
            style="width: 100%"
            placeholder="选择或输入能力标识（如 ImageGenerator）"
          >
            <el-option
              v-for="r in registeredRows"
              :key="r.capability"
              :label="capabilityLabel(r.capability)"
              :value="r.capability"
            />
          </el-select>
        </el-form-item>
        <el-form-item label="成本(分/次)">
          <el-input-number v-model="rateForm.costCentsPerCall" :min="0" style="width: 100%" />
        </el-form-item>
        <el-form-item label="积分/次">
          <el-input-number v-model="rateForm.creditsPerCall" :min="0" style="width: 100%" />
        </el-form-item>
        <el-form-item label="分成比例(bp)">
          <el-input-number v-model="rateForm.shareRatioBp" :min="0" :max="10000" :step="100" style="width: 100%" />
        </el-form-item>
        <el-form-item label="备注">
          <el-input v-model="rateForm.notes" />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="rateDialog = false">取消</el-button>
        <el-button type="primary" :loading="submitting" @click="submitRate">保存</el-button>
      </template>
    </el-dialog>
  </div>
</template>

<script setup>
import { ref, reactive, computed, onMounted } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { Refresh, RefreshRight, Plus } from '@element-plus/icons-vue'
import { adminApi, pluginApi } from '@/api/admin'
import PageHeader from '@/components/PageHeader.vue'
import ModelConfigPanel from './ModelConfigPanel.vue'
import { centsToYuan, formatTime } from '@/utils/format'
import { ROLES, PROJECT_STATUS_TAG, capabilityLabel, providerLabel } from '@/utils/constants'

const loading = ref(false)
const reloading = ref(false)
const submitting = ref(false)
const tab = ref('overview')

const overview = ref(null)
const health = ref(null)
const users = ref([])
const adminPlans = ref([])
const rates = ref([])
const adminTeams = ref([])

const userQuery = reactive({ q: '', role: '' })
const userDialog = ref(false)
const userRef = ref()
const userForm = reactive({ username: '', displayName: '', password: '', role: 'EDITOR', credits: 5000 })
const userRules = {
  username: [{ required: true, message: '请输入用户名', trigger: 'blur' }],
  password: [{ required: true, min: 6, message: '密码至少 6 位', trigger: 'blur' }],
}

const grantDialog = ref(false)
const grantTarget = ref(null)
const grantAmount = ref(1000)
const grantMemo = ref('')

const resetDialog = ref(false)
const resetTarget = ref(null)
const resetPassword = ref('')

const planDialog = ref(false)
const planRef = ref()
const planForm = reactive({})
const planRules = { code: [{ required: true, message: '请输入 code', trigger: 'blur' }] }

const rateDialog = ref(false)
const rateRef = ref()
const rateForm = reactive({})
const rateRules = {
  providerId: [{ required: true, message: '请选择或输入平台', trigger: 'change' }],
  capability: [{ required: true, message: '请选择或输入能力', trigger: 'change' }],
}

/** ROLES 是 { code: label } 映射，下拉用它的 key */
const roleKeys = Object.keys(ROLES)

const registeredRows = computed(() => {  const reg = health.value?.registered || {}
  return Object.entries(reg).map(([capability, providers]) => ({
    capability,
    providers: Array.isArray(providers) ? providers : [String(providers)],
  }))
})

/** 已注册平台的并集，给费率表单做下拉候选（显示中文名，写回原始 id）。 */
const allRegisteredProviders = computed(() => {
  const set = new Set()
  registeredRows.value.forEach((r) => (r.providers || []).forEach((p) => set.add(p)))
  return [...set].sort()
})

const mockRows = computed(() => {
  const mock = health.value?.mockCapabilities || {}
  return Object.entries(mock).map(([cap, v]) => {
    const targets = (Array.isArray(v) ? v : [v]).map(providerLabel).join('、')
    return `${capabilityLabel(cap)} → ${targets}`
  })
})

const pluginRows = computed(() => {
  const plugins = health.value?.plugins
  if (!plugins) return []
  const list = Array.isArray(plugins) ? plugins : plugins.plugins || []
  return list.map((p) => ({
    id: p.id || p.pluginId || p.name,
    version: p.version,
    state: p.state || p.status,
    provider: p.provider || p.providerClass || '—',
  }))
})

function fmtNum(v) {
  if (v == null) return '—'
  return Number(v).toLocaleString('zh-CN')
}
function statusTag(k) {
  return PROJECT_STATUS_TAG?.[k] || 'info'
}

async function loadAll() {
  loading.value = true
  try {
    const [ov, hl, us, pl, rt, tm] = await Promise.all([
      adminApi.overview().catch(() => null),
      adminApi.health().catch(() => null),
      adminApi.users().catch(() => []),
      adminApi.plans().catch(() => []),
      adminApi.rates().catch(() => []),
      adminApi.teams().catch(() => []),
    ])
    overview.value = ov
    health.value = hl
    users.value = Array.isArray(us) ? us : []
    adminPlans.value = Array.isArray(pl) ? pl : []
    rates.value = Array.isArray(rt) ? rt : []
    adminTeams.value = Array.isArray(tm) ? tm : []
  } finally {
    loading.value = false
  }
}

async function loadUsers() {
  const res = await adminApi
    .users({ q: userQuery.q || undefined, role: userQuery.role || undefined })
    .catch(() => [])
  users.value = Array.isArray(res) ? res : []
}

async function reloadPlugins() {
  reloading.value = true
  try {
    const res = await pluginApi.reload()
    ElMessage.success('插件已重载')
    health.value = { ...health.value, plugins: res }
  } finally {
    reloading.value = false
  }
}

// ---------------- 用户 ----------------
function openUserDialog() {
  userForm.username = ''
  userForm.displayName = ''
  userForm.password = ''
  userForm.role = 'EDITOR'
  userForm.credits = 5000
  userDialog.value = true
}

async function submitUser() {
  await userRef.value?.validate().catch(() => Promise.reject())
  submitting.value = true
  try {
    await adminApi.createUser({ ...userForm })
    ElMessage.success('用户已创建')
    userDialog.value = false
    loadAll()
  } finally {
    submitting.value = false
  }
}

async function changeRole(row, role) {
  try {
    await adminApi.updateUser(row.id, { role })
    ElMessage.success('角色已更新')
    row.role = role
  } catch {
    loadUsers()
  }
}

async function toggleEnabled(row, enabled) {
  try {
    await adminApi.updateUser(row.id, { enabled })
    row.enabled = enabled
    ElMessage.success(enabled ? '已启用' : '已停用')
  } catch {
    loadUsers()
  }
}

function openGrant(row) {
  grantTarget.value = row
  grantAmount.value = 1000
  grantMemo.value = ''
  grantDialog.value = true
}

async function submitGrant() {
  submitting.value = true
  try {
    const res = await adminApi.grantCredits(grantTarget.value.id, grantAmount.value, grantMemo.value)
    ElMessage.success(`发放成功，余额 ${res?.balanceAfter ?? '—'}`)
    grantDialog.value = false
    loadAll()
  } finally {
    submitting.value = false
  }
}

function openReset(row) {
  resetTarget.value = row
  resetPassword.value = ''
  resetDialog.value = true
}

async function submitReset() {
  if (!resetPassword.value || resetPassword.value.length < 6) {
    ElMessage.warning('新密码至少 6 位')
    return
  }
  submitting.value = true
  try {
    await adminApi.resetPassword(resetTarget.value.id, resetPassword.value)
    ElMessage.success('密码已重置')
    resetDialog.value = false
  } finally {
    submitting.value = false
  }
}

function removeUser(row) {
  ElMessageBox.confirm(`确定删除用户「${row.username}」？`, '删除确认', { type: 'warning' })
    .then(async () => {
      await adminApi.removeUser(row.id)
      ElMessage.success('已删除')
      loadAll()
    })
    .catch(() => {})
}

// ---------------- 套餐 ----------------
function openPlanDialog(row) {
  Object.assign(
    planForm,
    row
      ? { ...row }
      : {
          id: null,
          code: '',
          name: '',
          priceCents: 0,
          cycle: 'MONTHLY',
          monthlyCredits: 0,
          maxProjects: 10,
          maxSeats: 1,
          forTeam: false,
          enabled: true,
          features: '',
        }
  )
  planDialog.value = true
}

async function submitPlan() {
  await planRef.value?.validate().catch(() => Promise.reject())
  submitting.value = true
  try {
    const body = { ...planForm }
    delete body.id
    await adminApi.upsertPlan(body)
    ElMessage.success('套餐已保存')
    planDialog.value = false
    loadAll()
  } finally {
    submitting.value = false
  }
}

function removePlan(row) {
  ElMessageBox.confirm(`确定删除套餐「${row.code}」？`, '删除确认', { type: 'warning' })
    .then(async () => {
      const res = await adminApi.removePlan(row.id)
      if (res?.softDeleted) {
        ElMessage.warning(res.note || '该套餐仍有生效订阅，已改为下架')
      } else {
        ElMessage.success('已删除')
      }
      loadAll()
    })
    .catch(() => {})
}

// ---------------- 费率 ----------------
function openRateDialog(row) {
  Object.assign(
    rateForm,
    row
      ? { ...row }
      : {
          id: null,
          providerId: '',
          capability: '',
          costCentsPerCall: 0,
          creditsPerCall: 0,
          shareRatioBp: 0,
          currency: 'CNY',
          notes: '',
        }
  )
  rateDialog.value = true
}

async function submitRate() {
  await rateRef.value?.validate().catch(() => Promise.reject())
  submitting.value = true
  try {
    const body = { ...rateForm }
    delete body.id
    await adminApi.upsertRate(body)
    ElMessage.success('费率已保存')
    rateDialog.value = false
    loadAll()
  } finally {
    submitting.value = false
  }
}

function removeRate(row) {
  ElMessageBox.confirm(`确定删除费率「${providerLabel(row.providerId)} / ${capabilityLabel(row.capability)}」？`, '删除确认', { type: 'warning' })
    .then(async () => {
      await adminApi.removeRate(row.id)
      ElMessage.success('已删除')
      loadAll()
    })
    .catch(() => {})
}

// ---------------- 团队 ----------------
async function toggleTeam(row) {
  try {
    const res = await adminApi.toggleTeam(row.id)
    row.enabled = res?.enabled ?? !row.enabled
    ElMessage.success(row.enabled ? '已启用' : '已停用')
  } catch {
    loadAll()
  }
}

onMounted(loadAll)
</script>

<style scoped>
.stat-row {
  margin-bottom: 16px;
}
.stat-card {
  text-align: center;
}
.stat-label {
  font-size: 13px;
  color: var(--el-text-color-secondary);
  margin-bottom: 6px;
}
.stat-value {
  font-size: 24px;
  font-weight: 600;
  color: var(--el-color-primary);
}
.stat-sub {
  font-size: 12px;
  color: var(--el-text-color-secondary);
  margin-top: 4px;
}
.block {
  margin-bottom: 16px;
}
.card-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
}
.sub-title {
  font-size: 13px;
  font-weight: 600;
  margin: 14px 0 8px;
  color: var(--el-text-color-regular);
}
.kv-row {
  display: flex;
  align-items: center;
  justify-content: space-between;
  padding: 6px 0;
  border-bottom: 1px dashed var(--el-border-color-lighter);
}
.tag-cloud {
  display: flex;
  flex-wrap: wrap;
  gap: 8px;
}
.filter-row {
  display: flex;
  align-items: center;
  gap: 12px;
  margin-bottom: 12px;
}
.hint {
  font-size: 12px;
  color: var(--el-text-color-secondary);
}
.empty-note {
  padding: 16px;
  color: var(--el-text-color-secondary);
  font-size: 13px;
}
.mono {
  font-family: Consolas, Monaco, monospace;
}
</style>
