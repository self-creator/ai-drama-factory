<template>
  <div class="login-page">
    <div class="login-card">
      <div class="brand">
        <el-icon class="brand-icon"><VideoCamera /></el-icon>
        <div>
          <h1>AI 短剧工厂</h1>
          <p class="muted">插件化 · 事件驱动 · 11 道工序自动化生产</p>
        </div>
      </div>

      <el-tabs v-model="tab" stretch>
        <el-tab-pane label="登录" name="login">
          <el-form ref="loginRef" :model="loginForm" :rules="rules" label-position="top" @submit.prevent>
            <el-form-item label="用户名" prop="username">
              <el-input v-model="loginForm.username" placeholder="admin" size="large" :prefix-icon="User" />
            </el-form-item>
            <el-form-item label="密码" prop="password">
              <el-input
                v-model="loginForm.password"
                type="password"
                show-password
                placeholder="admin123"
                size="large"
                :prefix-icon="Lock"
                @keyup.enter="doLogin"
              />
            </el-form-item>
            <el-button type="primary" size="large" style="width: 100%" :loading="loading" @click="doLogin">
              登录
            </el-button>
          </el-form>
        </el-tab-pane>

        <el-tab-pane label="注册" name="register">
          <el-form ref="regRef" :model="regForm" :rules="regRules" label-position="top" @submit.prevent>
            <el-form-item label="用户名" prop="username">
              <el-input v-model="regForm.username" placeholder="至少 3 位" size="large" :prefix-icon="User" />
            </el-form-item>
            <el-form-item label="昵称" prop="displayName">
              <el-input v-model="regForm.displayName" placeholder="可留空" size="large" />
            </el-form-item>
            <el-form-item label="密码" prop="password">
              <el-input
                v-model="regForm.password"
                type="password"
                show-password
                placeholder="至少 6 位"
                size="large"
                :prefix-icon="Lock"
                @keyup.enter="doRegister"
              />
            </el-form-item>
            <el-button type="primary" size="large" style="width: 100%" :loading="loading" @click="doRegister">
              注册并登录
            </el-button>
            <p class="muted tip">新账号默认「内容编辑」角色，赠 100 积分用于试用</p>
          </el-form>
        </el-tab-pane>
      </el-tabs>

      <el-divider>演示账号</el-divider>
      <div class="demo-accounts">
        <el-button v-for="a in demos" :key="a.username" size="small" @click="fill(a)">
          {{ a.label }}
        </el-button>
      </div>
    </div>
  </div>
</template>

<script setup>
import { ref, reactive } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ElMessage } from 'element-plus'
import { User, Lock } from '@element-plus/icons-vue'
import { useUserStore } from '@/stores/user'
import { useNotificationStore } from '@/stores/notification'

const route = useRoute()
const router = useRouter()
const userStore = useUserStore()
const noticeStore = useNotificationStore()

const tab = ref('login')
const loading = ref(false)

const loginRef = ref()
const regRef = ref()

const loginForm = reactive({ username: 'admin', password: 'admin123' })
const regForm = reactive({ username: '', displayName: '', password: '' })

const rules = {
  username: [{ required: true, message: '请输入用户名', trigger: 'blur' }],
  password: [{ required: true, message: '请输入密码', trigger: 'blur' }],
}
const regRules = {
  username: [
    { required: true, message: '请输入用户名', trigger: 'blur' },
    { min: 3, message: '用户名至少 3 位', trigger: 'blur' },
  ],
  password: [
    { required: true, message: '请输入密码', trigger: 'blur' },
    { min: 6, message: '密码至少 6 位', trigger: 'blur' },
  ],
}

const demos = [
  { label: '管理员 admin', username: 'admin', password: 'admin123' },
  { label: '编辑 editor', username: 'editor', password: 'editor123' },
  { label: '审核 reviewer', username: 'reviewer', password: 'reviewer123' },
]

function fill(a) {
  tab.value = 'login'
  loginForm.username = a.username
  loginForm.password = a.password
}

async function doLogin() {
  await loginRef.value?.validate().catch(() => Promise.reject())
  loading.value = true
  try {
    const u = await userStore.login(loginForm.username, loginForm.password)
    noticeStore.startPolling()
    ElMessage.success(`欢迎回来，${u.displayName || u.username}`)
    router.replace(route.query.redirect || '/workspace')
  } catch {
    // http 层已提示
  } finally {
    loading.value = false
  }
}

async function doRegister() {
  await regRef.value?.validate().catch(() => Promise.reject())
  loading.value = true
  try {
    const u = await userStore.register({ ...regForm })
    noticeStore.startPolling()
    ElMessage.success(`注册成功，欢迎 ${u.displayName || u.username}`)
    router.replace('/workspace')
  } catch {
    // http 层已提示
  } finally {
    loading.value = false
  }
}
</script>

<style scoped>
.login-page {
  height: 100vh;
  display: flex;
  align-items: center;
  justify-content: center;
  background: linear-gradient(135deg, #1f2d3d 0%, #2c3e50 50%, #409eff 140%);
}
.login-card {
  width: 400px;
  background: #fff;
  border-radius: 12px;
  padding: 32px;
  box-shadow: 0 12px 40px rgba(0, 0, 0, 0.25);
}
.brand {
  display: flex;
  align-items: center;
  gap: 12px;
  margin-bottom: 20px;
}
.brand-icon {
  font-size: 40px;
  color: #409eff;
}
.brand h1 {
  margin: 0;
  font-size: 20px;
}
.brand p {
  margin: 4px 0 0;
  font-size: 12px;
}
.tip {
  font-size: 12px;
  text-align: center;
  margin: 10px 0 0;
}
.demo-accounts {
  display: flex;
  gap: 8px;
  justify-content: center;
  flex-wrap: wrap;
}
</style>
