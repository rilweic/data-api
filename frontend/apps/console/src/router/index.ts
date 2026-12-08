import { createRouter, createWebHistory } from 'vue-router'
import MainLayout from '@/layouts/MainLayout.vue'
import { useSessionStore } from '@/stores/session'

const router = createRouter({
  history: createWebHistory(),
  routes: [
    { path: '/login', component: () => import('@/views/LoginView.vue'), meta: { public: true } },
    {
      path: '/',
      component: MainLayout,
      redirect: '/dashboard',
      children: [
        { path: 'catalog', component: () => import('@/views/DeveloperPortalView.vue'), meta: { title: 'API 开放市场', developerSection: 'catalog' } },
        { path: 'apps', component: () => import('@/views/DeveloperPortalView.vue'), meta: { title: '我的应用与凭证', developerSection: 'apps' } },
        { path: 'subscriptions', component: () => import('@/views/DeveloperPortalView.vue'), meta: { title: '我的版本订阅与配额', developerSection: 'subscriptions' } },
        { path: 'dashboard', component: () => import('@/views/DashboardView.vue'), meta: { title: '概览', requiresWorkspace: true } },
        { path: 'workspaces', component: () => import('@/views/WorkspacesView.vue'), meta: { title: '空间与成员', requiresWorkspace: true } },
        { path: 'apis', component: () => import('@/views/DataApisView.vue'), meta: { title: 'Data API 管理', requiresWorkspace: true } },
        { path: 'datasources', component: () => import('@/views/DatasourcesView.vue'), meta: { title: '数据源与白名单', requiresWorkspace: true } },
        { path: 'governance', component: () => import('@/views/GovernanceView.vue'), meta: { title: '流量治理与审批', requiresWorkspace: true, requiresWorkspaceAdmin: true } },
        { path: 'access-logs', component: () => import('@/views/AccessLogsView.vue'), meta: { title: '调用日志审计', requiresWorkspace: true } },
      ],
    },
  ],
})

router.beforeEach(async (to) => {
  if (to.meta.public) return true
  const token = localStorage.getItem('data_api_console_token')
  if (!token) return { path: '/login', query: { redirect: to.fullPath } }
  const session = useSessionStore()
  if (!session.loaded) {
    try {
      await session.load()
    } catch {
      return { path: '/login', query: { redirect: to.fullPath } }
    }
  }
  if (to.meta.requiresWorkspace && !session.currentWorkspaceId) return { path: '/catalog' }
  if (to.meta.requiresWorkspaceAdmin && !session.canManageCurrentWorkspace) return { path: '/dashboard' }
  return true
})

export default router
