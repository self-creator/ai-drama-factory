<template>
  <div class="page" v-loading="loading">
    <PageHeader title="团队协作" subtitle="建团 / 邀请码加入 / 成员 —— 阶段扣费始终记在实际操作人账本上，团队额度只是共享池视图">
      <template #actions>
        <el-button :icon="Refresh" @click="load">刷新</el-button>
        <el-button v-if="!team" type="primary" :icon="Plus" @click="createDialog = true">创建团队</el-button>
        <el-button v-if="!team" :icon="Link" @click="joinDialog = true">用邀请码加入</el-button>
      </template>
    </PageHeader>

    <!-- 已入团 -->
    <template v-if="team">
      <el-card shadow="never" class="block">
        <div class="team-head">
          <div>
            <div class="team-name">
              {{ team.name }}
              <el-tag v-if="!team.enabled" type="danger" size="small" style="margin-left: 8px">已停用</el-tag>
            </div>
            <div class="team-desc">{{ team.description || '暂无描述' }}</div>
          </div>
          <div class="team-invite">
            <div class="invite-label">邀请码</div>
            <div class="invite-code">
              <span class="mono">{{ team.inviteCode }}</span>
              <el-button size="small" text :icon="CopyDocument" @click="copyInvite">复制</el-button>
            </div>
          </div>
        </div>
        <el-divider />
        <el-descriptions :column="4" border size="small">
          <el-descriptions-item label="负责人 ID">
            <span class="mono">{{ team.ownerId }}</span>
          </el-descriptions-item>
          <el-descriptions-item label="成员数">{{ team.memberCount }}</el-descriptions-item>
          <el-descriptions-item label="团队积分">{{ fmtNum(team.credits) }}</el-descriptions-item>
          <el-descriptions-item label="创建时间">{{ formatTime(team.createdAt) }}</el-descriptions-item>
        </el-descriptions>
      </el-card>

      <el-card shadow="never">
        <template #header>
          <div class="card-head">
            <span>团队成员</span>
            <el-tag effect="plain" size="small">共 {{ members.length }} 人</el-tag>
          </div>
        </template>
        <el-table :data="members" size="small" stripe>
          <el-table-column prop="displayName" label="显示名" min-width="140" />
          <el-table-column prop="username" label="用户名" min-width="140" />
          <el-table-column label="角色" width="120">
            <template #default="{ row }">
              <el-tag size="small" :type="row.role === 'ADMIN' ? 'danger' : 'primary'" effect="plain">
                {{ row.role }}
              </el-tag>
            </template>
          </el-table-column>
          <el-table-column label="个人积分" width="120">
            <template #default="{ row }">{{ fmtNum(row.credits) }}</template>
          </el-table-column>
          <el-table-column label="身份" width="110">
            <template #default="{ row }">
              <el-tag v-if="row.isOwner" size="small" type="warning">创建者</el-tag>
              <span v-else>成员</span>
            </template>
          </el-table-column>
          <template #empty><div class="empty-note">团队暂无成员</div></template>
        </el-table>
      </el-card>
    </template>

    <!-- 未入团 -->
    <el-card v-else shadow="never">
      <el-empty description="你还没有加入任何团队">
        <el-button type="primary" :icon="Plus" @click="createDialog = true">创建团队</el-button>
        <el-button :icon="Link" @click="joinDialog = true">用邀请码加入</el-button>
      </el-empty>
    </el-card>

    <!-- 创建弹窗 -->
    <el-dialog v-model="createDialog" title="创建团队" width="440px">
      <el-form ref="createRef" :model="createForm" :rules="createRules" label-width="90px">
        <el-form-item label="团队名称" prop="name">
          <el-input v-model="createForm.name" placeholder="团队唯一名称" />
        </el-form-item>
        <el-form-item label="描述">
          <el-input v-model="createForm.description" type="textarea" :rows="3" placeholder="可选" />
        </el-form-item>
      </el-form>
      <el-alert
        type="info"
        :closable="false"
        show-icon
        title="创建后你会自动成为团队成员，并可把邀请码发给同事"
      />
      <template #footer>
        <el-button @click="createDialog = false">取消</el-button>
        <el-button type="primary" :loading="submitting" @click="submitCreate">创建</el-button>
      </template>
    </el-dialog>

    <!-- 加入弹窗 -->
    <el-dialog v-model="joinDialog" title="加入团队" width="400px">
      <el-form label-width="90px">
        <el-form-item label="邀请码">
          <el-input v-model="inviteCode" placeholder="8 位邀请码" maxlength="8" style="text-transform: uppercase" />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="joinDialog = false">取消</el-button>
        <el-button type="primary" :loading="submitting" @click="submitJoin">加入</el-button>
      </template>
    </el-dialog>
  </div>
</template>

<script setup>
import { ref, reactive, onMounted } from 'vue'
import { ElMessage } from 'element-plus'
import { Refresh, Plus, Link, CopyDocument } from '@element-plus/icons-vue'
import { teamApi } from '@/api/workspace'
import { useUserStore } from '@/stores/user'
import PageHeader from '@/components/PageHeader.vue'
import { formatTime } from '@/utils/format'

const userStore = useUserStore()
const loading = ref(false)
const team = ref(null)
const members = ref([])
const createDialog = ref(false)
const joinDialog = ref(false)
const submitting = ref(false)
const inviteCode = ref('')
const createRef = ref()
const createForm = reactive({ name: '', description: '' })

const createRules = {
  name: [{ required: true, message: '请输入团队名称', trigger: 'blur' }],
}

function fmtNum(v) {
  if (v == null) return '—'
  return Number(v).toLocaleString('zh-CN')
}

async function load() {
  loading.value = true
  try {
    const t = await teamApi.mine().catch(() => null)
    team.value = t
    if (t?.id) {
      const m = await teamApi.members(t.id).catch(() => null)
      members.value = m?.members || []
    } else {
      members.value = []
    }
  } finally {
    loading.value = false
  }
}

async function submitCreate() {
  await createRef.value?.validate().catch(() => Promise.reject())
  submitting.value = true
  try {
    await teamApi.create({ ...createForm })
    ElMessage.success('团队已创建')
    createDialog.value = false
    createForm.name = ''
    createForm.description = ''
    // 用户 teamId 变了，刷新一下
    userStore.fetchMe()
    await load()
  } finally {
    submitting.value = false
  }
}

async function submitJoin() {
  if (!inviteCode.value) {
    ElMessage.warning('请输入邀请码')
    return
  }
  submitting.value = true
  try {
    await teamApi.join(inviteCode.value.trim().toUpperCase())
    ElMessage.success('已加入团队')
    joinDialog.value = false
    inviteCode.value = ''
    userStore.fetchMe()
    await load()
  } finally {
    submitting.value = false
  }
}

async function copyInvite() {
  try {
    await navigator.clipboard.writeText(team.value.inviteCode)
    ElMessage.success('邀请码已复制')
  } catch {
    ElMessage.info(`邀请码：${team.value.inviteCode}`)
  }
}

onMounted(load)
</script>

<style scoped>
.block {
  margin-bottom: 16px;
}
.team-head {
  display: flex;
  justify-content: space-between;
  align-items: flex-start;
  gap: 24px;
}
.team-name {
  font-size: 20px;
  font-weight: 600;
}
.team-desc {
  font-size: 13px;
  color: var(--el-text-color-secondary);
  margin-top: 6px;
}
.team-invite {
  text-align: right;
}
.invite-label {
  font-size: 12px;
  color: var(--el-text-color-secondary);
  margin-bottom: 4px;
}
.invite-code {
  display: flex;
  align-items: center;
  gap: 6px;
  font-size: 20px;
  font-weight: 700;
  letter-spacing: 2px;
  color: var(--el-color-primary);
}
.card-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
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
