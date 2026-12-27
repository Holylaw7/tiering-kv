import { createRouter, createWebHashHistory } from 'vue-router'
import { useAuthStore } from '@/stores/auth'

const router = createRouter({
  history: createWebHashHistory(),
  routes: [
    {
      path: '/login',
      name: 'login',
      component: () => import('@/views/LoginView.vue'),
      meta: { public: true, title: '登录' }
    },
    {
      path: '/',
      component: () => import('@/layouts/DefaultLayout.vue'),
      redirect: '/dashboard',
      children: [
        { path: 'dashboard', name: 'dashboard', component: () => import('@/views/DashboardView.vue'), meta: { title: '运行总览', icon: 'Odometer' } },
        { path: 'topology', name: 'topology', component: () => import('@/views/TopologyView.vue'), meta: { title: '集群拓扑', icon: 'Share' } },
        { path: 'instances', name: 'instances', component: () => import('@/views/InstancesView.vue'), meta: { title: '实例管理', icon: 'Coin' } },
        { path: 'keyspace', name: 'keyspace', component: () => import('@/views/KeyspaceView.vue'), meta: { title: '键空间', icon: 'Grid' } },
        { path: 'multimodel', name: 'multimodel', component: () => import('@/views/MultiModelView.vue'), meta: { title: '多模型工作台', icon: 'Cpu' } },
        { path: 'terminal', name: 'terminal', component: () => import('@/views/TerminalView.vue'), meta: { title: '在线终端', icon: 'Monitor' } },
        { path: 'alerts', name: 'alerts', component: () => import('@/views/AlertsView.vue'), meta: { title: '告警中心', icon: 'Bell' } },
        { path: 'slowlog', name: 'slowlog', component: () => import('@/views/SlowLogView.vue'), meta: { title: '慢查询日志', icon: 'Timer' } },
        { path: 'ops-logs', name: 'ops-logs', component: () => import('@/views/OpsLogsView.vue'), meta: { title: '运维日志', icon: 'Tickets', opsOnly: true } },
        { path: 'backups', name: 'backups', component: () => import('@/views/BackupsView.vue'), meta: { title: '备份恢复', icon: 'Files' } },
        { path: 'audit', name: 'audit', component: () => import('@/views/AuditView.vue'), meta: { title: '审计日志', icon: 'Document', adminOnly: true } },
        { path: 'system', name: 'system', component: () => import('@/views/SystemView.vue'), meta: { title: '系统信息', icon: 'Setting' } },
        { path: 'api-keys', name: 'api-keys', component: () => import('@/views/ApiKeysView.vue'), meta: { title: 'API Key 管理', icon: 'Key' } },
        { path: 'users', name: 'users', component: () => import('@/views/UsersView.vue'), meta: { title: '用户管理', icon: 'User', adminOnly: true } }
      ]
    },
    { path: '/:pathMatch(.*)*', redirect: '/dashboard' }
  ]
})

router.beforeEach(async (to) => {
  const auth = useAuthStore()
  if (!to.meta.public && !auth.isLoggedIn && !auth.hydrated) {
    await auth.hydrateFromCookie()
  }
  if (!to.meta.public && !auth.isLoggedIn) {
    return { path: '/login', query: { redirect: to.fullPath } }
  }
  if (to.meta.adminOnly && !auth.isAdmin) {
    return { path: '/dashboard' }
  }
  if (to.meta.opsOnly && !auth.canOperate) {
    return { path: '/dashboard' }
  }
  return true
})

export default router
