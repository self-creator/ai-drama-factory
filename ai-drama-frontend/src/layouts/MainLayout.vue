<template>
  <el-container class="layout">
    <!-- 侧边栏 -->
    <el-aside :width="collapsed ? '64px' : '220px'" class="sidebar">
      <div class="brand" @click="$router.push('/workspace')">
        <el-icon class="brand-icon"><VideoCamera /></el-icon>
        <span v-show="!collapsed" class="brand-text">AI 短剧工厂</span>
      </div>

      <el-menu
        :default-active="activeMenu"
        :collapse="collapsed"
        :collapse-transition="false"
        background-color="#1f2d3d"
        text-color="#c0c4cc"
        active-text-color="#ffffff"
        router
      >
        <template v-for="(items, group) in menuGroups" :key="group">
          <div v-show="!collapsed" class="menu-group">{{ group }}</div>
          <el-menu-item v-for="m in items" :key="m.name" :index="m.path">
            <el-icon><component :is="m.icon" /></el-icon>
            <template #title>{{ m.title }}</template>
          </el-menu-item>
        </template>
      </el-menu>
    </el-aside>

    <el-container>
      <!-- 顶栏 -->
      <el-header class="topbar">
        <div class="topbar-left">
          <el-icon class="collapse-btn" @click="collapsed = !collapsed">
            <Fold v-if="!collapsed" />
            <Expand v-else />
          </el-icon>
          <span class="topbar-title">{{ $route.meta.title || '' }}</span>
        </div>

        <div class="topbar-right">
          <!-- 余额 -->
          <el-tag type="warning" effect="plain" class="credit-tag" @click="$router.push('/billing')">
            <el-icon><Coin /></el-icon>
            <span>{{ userStore.credits }} 积分</span>
          </el-tag>

          <!-- 通知铃铛 -->
          <el-badge :value="noticeStore.unread" :hidden="noticeStore.unread === 0" :max="99">
            <el-icon class="bell" @click="$router.push('/notifications')"><Bell /></el-icon>
          </el-badge>

          <!-- 用户菜单 -->
          <el-dropdown @command="onUserCommand">
            <div class="user-chip">
              <el-avatar :size="30" class="avatar">{{ userStore.initial }}</el-avatar>
              <span class="user-name">{{ userStore.displayName }}</span>
              <el-tag size="small" effect="plain">{{ roleLabel }}</el-tag>
            </div>
            <template #dropdown>
              <el-dropdown-menu>
                <el-dropdown-item command="workspace">
                  <el-icon><HomeFilled /></el-icon>工作台
                </el-dropdown-item>
                <el-dropdown-item command="refresh">
                  <el-icon><Refresh /></el-icon>刷新用户信息
                </el-dropdown-item>
                <el-dropdown-item divided command="logout">
                  <el-icon><SwitchButton /></el-icon>退出登录
                </el-dropdown-item>
              </el-dropdown-menu>
            </template>
          </el-dropdown>
        </div>
      </el-header>

      <!-- 内容 -->
      <el-main class="main">
        <router-view v-slot="{ Component }">
          <keep-alive :include="[]">
            <component :is="Component" />
          </keep-alive>
        </router-view>
      </el-main>
    </el-container>
  </el-container>
</template>

<script setup>
import { ref, computed, onMounted, onBeforeUnmount } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ElMessage, ElMessageBox } from 'element-plus'
import { useUserStore } from '@/stores/user'
import { useNotificationStore } from '@/stores/notification'
import { ROLES } from '@/utils/constants'

const route = useRoute()
const router = useRouter()
const userStore = useUserStore()
const noticeStore = useNotificationStore()

const collapsed = ref(false)

/** 从路由表推导菜单，按 group 分组、按 admin 权限过滤（README §2.1：不手写清单）。 */
const menuGroups = computed(() => {
  const layout = router.getRoutes().find((r) => r.path === '/' && r.children)
  const groups = {}
  const routes = layout?.children || []
  for (const r of routes) {
    const m = r.meta || {}
    if (m.hidden || !m.title || !m.group) continue
    if (m.admin && !userStore.isAdmin) continue
    const path = '/' + r.path
    ;(groups[m.group] ||= []).push({ name: r.name, path, title: m.title, icon: m.icon })
  }
  return groups
})

const activeMenu = computed(() => {
  // 详情页高亮列表菜单
  if (route.name === 'drama-detail') return '/dramas'
  return route.path
})

const roleLabel = computed(() => ROLES[userStore.role] || '未登录')

function onUserCommand(cmd) {
  if (cmd === 'workspace') router.push('/workspace')
  else if (cmd === 'refresh') {
    userStore.fetchMe().then(() => ElMessage.success('已刷新'))
  } else if (cmd === 'logout') {
    ElMessageBox.confirm('确定退出登录？', '提示', { type: 'warning' })
      .then(() => {
        noticeStore.stopPolling()
        userStore.logout()
        router.push('/login')
      })
      .catch(() => {})
  }
}

onMounted(() => {
  if (userStore.isLoggedIn) noticeStore.startPolling()
})
onBeforeUnmount(() => noticeStore.stopPolling())
</script>

<style scoped>
.layout {
  height: 100vh;
}

.sidebar {
  background: var(--drama-sidebar-bg);
  transition: width 0.2s;
  overflow-x: hidden;
}

.brand {
  height: 56px;
  display: flex;
  align-items: center;
  gap: 10px;
  padding: 0 16px;
  color: #fff;
  cursor: pointer;
  white-space: nowrap;
  border-bottom: 1px solid rgba(255, 255, 255, 0.08);
}
.brand-icon {
  font-size: 22px;
  color: #409eff;
}
.brand-text {
  font-size: 16px;
  font-weight: 600;
}

.sidebar :deep(.el-menu) {
  border-right: none;
}

.menu-group {
  padding: 14px 16px 6px;
  font-size: 12px;
  color: #6c7a89;
  letter-spacing: 1px;
}

.topbar {
  height: 56px;
  display: flex;
  align-items: center;
  justify-content: space-between;
  background: #fff;
  border-bottom: 1px solid #ebeef5;
  padding: 0 16px;
}
.topbar-left {
  display: flex;
  align-items: center;
  gap: 12px;
}
.collapse-btn {
  font-size: 20px;
  cursor: pointer;
  color: #606266;
}
.topbar-title {
  font-size: 16px;
  font-weight: 600;
}
.topbar-right {
  display: flex;
  align-items: center;
  gap: 18px;
}
.credit-tag {
  cursor: pointer;
  display: inline-flex;
  align-items: center;
  gap: 4px;
}
.bell {
  font-size: 20px;
  cursor: pointer;
  color: #606266;
  display: block;
}
.user-chip {
  display: flex;
  align-items: center;
  gap: 8px;
  cursor: pointer;
  outline: none;
}
.avatar {
  background: #409eff;
  color: #fff;
  font-size: 13px;
}
.user-name {
  font-size: 14px;
}

.main {
  background: var(--drama-bg);
  padding: 0;
  overflow-y: auto;
}
</style>
