<template>
  <div class="page" v-loading="loading">
    <PageHeader title="矩阵账号" subtitle="绑定平台账号 · 不存明文凭证（凭据只做标记，授权在平台侧完成）">
      <template #actions>
        <el-button :icon="Refresh" @click="load">刷新</el-button>
        <el-button type="primary" :icon="Plus" @click="openBind">绑定账号</el-button>
      </template>
    </PageHeader>

    <el-card shadow="never">
      <el-table :data="list" size="small" stripe>
        <el-table-column label="平台" width="160">
          <template #default="{ row }">
            <el-tag effect="plain">{{ row.platformId }}</el-tag>
          </template>
        </el-table-column>
        <el-table-column prop="accountName" label="账号名" min-width="140" />
        <el-table-column prop="externalAccountId" label="平台账号 ID" min-width="160">
          <template #default="{ row }"><span class="mono">{{ row.externalAccountId || '—' }}</span></template>
        </el-table-column>
        <el-table-column prop="followers" label="粉丝数" width="100">
          <template #default="{ row }">{{ row.followers ?? '—' }}</template>
        </el-table-column>
        <el-table-column label="授权" width="90">
          <template #default="{ row }">
            <el-tag size="small" :type="row.authorized ? 'success' : 'warning'">
              {{ row.authorized ? '已授权' : '未授权' }}
            </el-tag>
          </template>
        </el-table-column>
        <el-table-column label="启用" width="80">
          <template #default="{ row }">
            <el-switch :model-value="row.enabled" @change="(v) => toggle(row, v)" />
          </template>
        </el-table-column>
        <el-table-column label="绑定时间" width="170">
          <template #default="{ row }">{{ formatTime(row.createdAt) }}</template>
        </el-table-column>
        <el-table-column label="操作" width="200" fixed="right">
          <template #default="{ row }">
            <el-button size="small" @click="authorize(row, !row.authorized)">
              {{ row.authorized ? '取消授权' : '标记授权' }}
            </el-button>
            <el-button size="small" type="danger" plain @click="unbind(row)">解绑</el-button>
          </template>
        </el-table-column>
        <template #empty><div class="empty-note">还没有绑定任何账号</div></template>
      </el-table>
    </el-card>

    <el-dialog v-model="dialog" title="绑定平台账号" width="480px">
      <el-alert
        type="info"
        :closable="false"
        show-icon
        title="安全说明"
        description="此处只登记账号信息，不会收集或存储任何明文密码 / token。真正的平台授权在对应平台侧完成后，回到这里点「标记授权」。"
        style="margin-bottom: 16px"
      />
      <el-form ref="formRef" :model="form" :rules="rules" label-width="120px">
        <el-form-item label="平台" prop="platformId">
          <el-select v-model="form.platformId" placeholder="选择平台" style="width: 100%">
            <el-option
              v-for="p in platforms"
              :key="p.platformId"
              :label="p.displayName || p.platformId"
              :value="p.platformId"
            />
          </el-select>
        </el-form-item>
        <el-form-item label="账号名" prop="accountName">
          <el-input v-model="form.accountName" placeholder="展示用名称" />
        </el-form-item>
        <el-form-item label="平台账号 ID">
          <el-input v-model="form.externalAccountId" placeholder="平台侧的用户 ID（可选）" />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="dialog = false">取消</el-button>
        <el-button type="primary" :loading="submitting" @click="submit">绑定</el-button>
      </template>
    </el-dialog>
  </div>
</template>

<script setup>
import { ref, reactive, onMounted } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { Refresh, Plus } from '@element-plus/icons-vue'
import { accountApi, distributionApi } from '@/api/distribution'
import PageHeader from '@/components/PageHeader.vue'
import { formatTime } from '@/utils/format'

const loading = ref(false)
const list = ref([])
const platforms = ref([])
const dialog = ref(false)
const submitting = ref(false)
const formRef = ref()
const form = reactive({ platformId: '', accountName: '', externalAccountId: '' })

const rules = {
  platformId: [{ required: true, message: '请选择平台', trigger: 'change' }],
  accountName: [{ required: true, message: '请输入账号名', trigger: 'blur' }],
}

async function load() {
  loading.value = true
  try {
    const [ls, pl] = await Promise.all([
      accountApi.list().catch(() => []),
      distributionApi.platforms().catch(() => ({ platforms: [] })),
    ])
    list.value = Array.isArray(ls) ? ls : ls?.items || []
    platforms.value = pl?.platforms || []
  } finally {
    loading.value = false
  }
}

function openBind() {
  dialog.value = true
  form.platformId = ''
  form.accountName = ''
  form.externalAccountId = ''
}

async function submit() {
  await formRef.value?.validate().catch(() => Promise.reject())
  submitting.value = true
  try {
    await accountApi.bind({ ...form })
    ElMessage.success('已绑定')
    dialog.value = false
    load()
  } finally {
    submitting.value = false
  }
}

async function authorize(row, authorized) {
  await accountApi.authorize(row.id, authorized)
  ElMessage.success(authorized ? '已标记授权' : '已取消授权')
  load()
}

async function toggle(row, enabled) {
  await accountApi.toggle(row.id, enabled)
  row.enabled = enabled
  ElMessage.success(enabled ? '已启用' : '已停用')
}

function unbind(row) {
  ElMessageBox.confirm(`确定解绑「${row.accountName}」？`, '解绑确认', { type: 'warning' })
    .then(async () => {
      await accountApi.unbind(row.id)
      ElMessage.success('已解绑')
      load()
    })
    .catch(() => {})
}

onMounted(load)
</script>
