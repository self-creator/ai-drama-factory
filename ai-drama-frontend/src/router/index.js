import { createRouter, createWebHistory } from 'vue-router'
import { useUserStore } from '@/stores/user'

/**
 * 路由表。meta:
 *   title    —— 页面标题（顶栏/菜单）
 *   icon     —— 侧边栏图标名（Element Plus 图标）
 *   group    —— 菜单分组
 *   admin    —— 仅 ADMIN 可见
 *   public   —— 免登录
 *   hidden   —— 不在侧边栏出现
 *
 * ★ 分组与顺序 = 生产链路（调研 → 创作 → 发布 → 反馈）。
 *
 * 侧边栏是从这张表**推导**的（MainLayout.menuGroups），而分组标题的先后
 * 取决于各 group **在 children 里首次出现的次序** —— 所以「改 group 名」
 * 必须连它下面节点的位置一起挪，否则菜单会按旧位置渲染出一团乱序。
 * 原分组是「总览/生产/模型/分发/数据/商业化/协作/系统」的职能切法，
 * 结果把"调研(市场看盘)"排在"创作(工作台)"之后，与用户的心智正好相反。
 */
const routes = [
  {
    path: '/login',
    name: 'login',
    component: () => import('@/views/Login.vue'),
    meta: { public: true, title: '登录', hidden: true },
  },
  {
    path: '/',
    component: () => import('@/layouts/MainLayout.vue'),
    redirect: '/workspace',
    children: [
      // ---------------- ① 调研：先看外面在火什么 ----------------
      {
        path: 'market',
        name: 'market',
        component: () => import('@/views/market/MarketView.vue'),
        meta: { title: '市场看盘', icon: 'DataLine', group: '① 调研' },
      },

      // ---------------- ② 创作：据此生产自己的内容 ----------------
      {
        path: 'workspace',
        name: 'workspace',
        component: () => import('@/views/workspace/WorkspaceView.vue'),
        meta: { title: '我的工作台', icon: 'HomeFilled', group: '② 创作' },
      },
      {
        path: 'dramas',
        name: 'dramas',
        component: () => import('@/views/drama/DramaList.vue'),
        meta: { title: '剧目管理', icon: 'Film', group: '② 创作' },
      },
      {
        path: 'dramas/:id',
        name: 'drama-detail',
        component: () => import('@/views/drama/DramaDetail.vue'),
        meta: { title: '剧目详情', hidden: true },
      },
      {
        path: 'novel-direct',
        name: 'novel-direct',
        component: () => import('@/views/novel/NovelDirectView.vue'),
        meta: { title: '小说直通', icon: 'Reading', group: '② 创作' },
      },

      // ---------------- ③ 发布：把成片推出去 ----------------
      // ★ 2026-10-11 隐藏：生产库 distribution_record = 0 行，且 3/4 平台是 mock 假发布
      //   （伪造 permalink）、真实插件 publish() 恒失败 ⇒ 留着只会误导。
      //   路由保留（可直接输地址进），只是不出现在侧边栏。
      {
        path: 'distributions',
        name: 'distributions',
        component: () => import('@/views/distribution/DistributionList.vue'),
        meta: { title: '分发管理', icon: 'Promotion', group: '③ 发布', hidden: true },
      },
      {
        path: 'accounts',
        name: 'accounts',
        component: () => import('@/views/account/AccountList.vue'),
        meta: { title: '矩阵账号', icon: 'Avatar', group: '③ 发布', hidden: true },
      },

      // ---------------- ④ 反馈：数据回流，反哺下一轮调研 ----------------
      // ★ 隐藏：生产库 analytics_snapshot / analytics_dropoff = 0 行，唯一 provider 是造数
      {
        path: 'analytics',
        name: 'analytics',
        component: () => import('@/views/analytics/AnalyticsView.vue'),
        meta: { title: '数据分析', icon: 'TrendCharts', group: '④ 反馈', hidden: true },
      },
      {
        path: 'notifications',
        name: 'notifications',
        component: () => import('@/views/notification/NotificationView.vue'),
        meta: { title: '站内通知', icon: 'Bell', group: '④ 反馈' },
      },

      // ---------------- 配置与管理：不占链路，属于底座 ----------------
      {
        path: 'models',
        name: 'models',
        component: () => import('@/views/model/ModelCenter.vue'),
        meta: { title: '模型选型', icon: 'Cpu', group: '配置与管理' },
      },
      {
        path: 'billing',
        name: 'billing',
        component: () => import('@/views/billing/BillingView.vue'),
        meta: { title: '订阅与计费', icon: 'Wallet', group: '配置与管理' },
      },
      // ★ 隐藏：单人使用（app_team = 1、app_user 仅 3 个 09-25 建的种子账号）
      {
        path: 'team',
        name: 'team',
        component: () => import('@/views/team/TeamView.vue'),
        meta: { title: '团队协作', icon: 'UserFilled', group: '配置与管理', hidden: true },
      },
      {
        path: 'admin',
        name: 'admin',
        component: () => import('@/views/admin/AdminView.vue'),
        meta: { title: '管理后台', icon: 'Setting', group: '配置与管理', admin: true },
      },
    ],
  },
  {
    path: '/:pathMatch(.*)*',
    name: 'not-found',
    component: () => import('@/views/NotFound.vue'),
    meta: { public: true, hidden: true },
  },
]

const router = createRouter({
  history: createWebHistory(),
  routes,
  scrollBehavior: () => ({ top: 0 }),
})

// ---------------- 守卫 ----------------
router.beforeEach(async (to) => {
  const userStore = useUserStore()

  // 首次进入：尝试用已存 token 恢复会话（/auth/me 未登录返回 401，被 http 层静默吞掉）
  if (!userStore.loaded) {
    await userStore.fetchMe()
  }

  if (to.meta.public) {
    // 已登录还去登录页 → 直接进工作台
    if (to.name === 'login' && userStore.isLoggedIn) {
      return { name: 'workspace' }
    }
    return true
  }

  if (!userStore.isLoggedIn) {
    return { name: 'login', query: { redirect: to.fullPath } }
  }

  if (to.meta.admin && !userStore.isAdmin) {
    return { name: 'workspace' }
  }

  return true
})

router.afterEach((to) => {
  const t = to.meta?.title
  document.title = t ? `${t} · AI 短剧工厂` : 'AI 短剧工厂'
})

export default router
