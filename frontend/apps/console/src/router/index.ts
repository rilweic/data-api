import { createRouter, createWebHistory } from 'vue-router'
import MainLayout from '@/layouts/MainLayout.vue'

const router = createRouter({
  history: createWebHistory(),
  routes: [
    { path: '/login', component: () => import('@/views/LoginView.vue'), meta: { public: true } },
    {
      path: '/',
      component: MainLayout,
      redirect: '/dashboard',
      children: [
        { path: 'dashboard', component: () => import('@/views/DashboardView.vue'), meta: { title: '概览' } },
        { path: 'apis', component: () => import('@/views/DataApisView.vue'), meta: { title: 'Data API 管理' } },
        { path: 'datasources', component: () => import('@/views/DatasourcesView.vue'), meta: { title: '数据源与白名单' } },
        { path: 'governance', component: () => import('@/views/GovernanceView.vue'), meta: { title: '流量治理与审批' } },
        { path: 'access-logs', component: () => import('@/views/AccessLogsView.vue'), meta: { title: '调用日志审计' } },
      ],
    },
  ],
})

router.beforeEach((to) => {
  if (to.meta.public) return true
  const token = localStorage.getItem('data_api_console_token')
  if (!token) return { path: '/login', query: { redirect: to.fullPath } }
  return true
})

export default router
