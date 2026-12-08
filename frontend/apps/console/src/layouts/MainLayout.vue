<script setup lang="ts">
import { ArrowDown, Coin, Connection, DArrowLeft, DArrowRight, DataBoard, Document, Histogram } from '@element-plus/icons-vue'
import { computed, ref } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { consoleApi } from '@/api'

const route = useRoute()
const router = useRouter()
const collapsed = ref(localStorage.getItem('data-api-sider-collapsed') === '1')
const currentWorkspaceId = ref(1)

const title = computed(() => (route.meta.title as string) ?? '')
const activeMenu = computed(() => route.path)

const menuGroups = [
  { title: '', items: [{ path: '/dashboard', title: '概览', icon: DataBoard }] },
  {
    title: '数据服务',
    items: [
      { path: '/apis', title: 'Data API 管理', icon: Connection },
      { path: '/datasources', title: '数据源与白名单', icon: Coin },
    ],
  },
  {
    title: '治理与审计',
    items: [
      { path: '/governance', title: '流量治理与审批', icon: Histogram },
      { path: '/access-logs', title: '调用日志审计', icon: Document },
    ],
  },
]

function toggle() {
  collapsed.value = !collapsed.value
  localStorage.setItem('data-api-sider-collapsed', collapsed.value ? '1' : '0')
}

async function logout() {
  try {
    await consoleApi.post('/auth/logout')
  } catch {
    // ignore network/session errors during logout cleanup
  } finally {
    localStorage.removeItem('data_api_console_token')
    router.replace('/login')
  }
}
</script>

<template>
  <div class="layout">
    <header class="header">
      <div class="brand">
        <span class="logo">
          <svg viewBox="0 0 24 24" width="18" height="18" fill="none" stroke="currentColor" stroke-width="2"
            stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">
            <ellipse cx="12" cy="5" rx="9" ry="3" />
            <path d="M21 12c0 1.66-4 3-9 3s-9-1.34-9-3" />
            <path d="M3 5v14c0 1.66 4 3 9 3s9-1.34 9-3V5" />
          </svg>
        </span>
        <span class="brand-name">数据服务平台</span>
        <span v-if="title" class="divider" />
        <span v-if="title" class="page-title">{{ title }}</span>
      </div>

      <div class="tools">
        <el-select v-model="currentWorkspaceId" size="default" style="width: 168px">
          <el-option :value="1" label="default · 默认空间" />
        </el-select>
        <el-dropdown trigger="click">
          <span class="user">
            <span class="avatar">A</span>
            系统管理员
            <span class="role">管理员</span>
            <el-icon class="caret"><ArrowDown /></el-icon>
          </span>
          <template #dropdown>
            <el-dropdown-menu>
              <el-dropdown-item @click="logout">退出登录</el-dropdown-item>
            </el-dropdown-menu>
          </template>
        </el-dropdown>
      </div>
    </header>

    <div class="body">
      <aside class="sider" :class="{ collapsed }">
        <div class="collapse" :title="collapsed ? '展开菜单' : '收起菜单'" @click="toggle">
          <el-icon><component :is="collapsed ? DArrowRight : DArrowLeft" /></el-icon>
        </div>
        <el-menu :default-active="activeMenu" :collapse="collapsed" :collapse-transition="false" router class="menu">
          <template v-for="group in menuGroups" :key="group.title">
            <li v-if="group.title" class="menu-group">
              <span v-if="!collapsed">{{ group.title }}</span>
            </li>
            <el-menu-item v-for="item in group.items" :key="item.path" :index="item.path">
              <el-icon><component :is="item.icon" /></el-icon>
              <template #title>{{ item.title }}</template>
            </el-menu-item>
          </template>
        </el-menu>
      </aside>

      <main class="content">
        <router-view />
      </main>
    </div>
  </div>
</template>

<style scoped>
.layout { display: flex; flex-direction: column; height: 100%; }
.header {
  position: relative; z-index: 10; flex: none; display: flex; align-items: center;
  justify-content: space-between; height: var(--app-header-height); padding: 0 24px 0 20px;
  background: #fff; box-shadow: 0 1px 4px rgba(0, 21, 41, 0.08);
}
.brand { display: flex; align-items: center; gap: 12px; }
.logo {
  display: inline-flex; align-items: center; justify-content: center; width: 32px; height: 32px;
  border-radius: 8px; color: #fff; background: linear-gradient(135deg, #4096ff, #1677ff);
}
.brand-name { font-size: 18px; font-weight: 600; color: var(--el-text-color-primary); }
.divider { width: 1px; height: 16px; background: var(--el-border-color); }
.page-title { color: var(--el-text-color-regular); }
.tools { display: flex; align-items: center; gap: 12px; }
.user {
  display: inline-flex; align-items: center; gap: 8px; height: 36px; padding: 0 12px;
  border: 1px solid var(--el-border-color-light); border-radius: 6px; cursor: pointer;
}
.user:hover { border-color: var(--el-color-primary-light-5); }
.avatar {
  display: inline-flex; align-items: center; justify-content: center; width: 22px; height: 22px;
  border-radius: 50%; font-size: 12px; color: #fff; background: var(--el-color-primary);
}
.role {
  padding: 0 6px; font-size: 12px; line-height: 20px; color: #fa541c;
  background: #fff2e8; border: 1px solid #ffbb96; border-radius: 4px;
}
.caret { color: var(--el-text-color-secondary); }
.body { flex: 1; display: flex; min-height: 0; }
.sider { flex: none; width: 220px; background: var(--app-sider-bg); transition: width 0.2s; overflow-y: auto; }
.sider.collapsed { width: 64px; }
.collapse { display: flex; justify-content: flex-end; padding: 16px 20px 8px; color: rgba(255, 255, 255, 0.75); cursor: pointer; }
.sider.collapsed .collapse { justify-content: center; padding: 16px 0 8px; }
.collapse:hover { color: #fff; }
.menu {
  --el-menu-bg-color: transparent; --el-menu-text-color: rgba(255, 255, 255, 0.9);
  --el-menu-hover-text-color: #fff; --el-menu-active-color: #fff;
  --el-menu-hover-bg-color: var(--app-sider-hover-bg);
  --el-menu-item-height: 52px; --el-menu-item-font-size: 15px; border-right: none;
}
.menu :deep(.el-menu-item) { padding-left: 24px !important; }
.menu-group { margin-top: 14px; padding: 6px 24px; color: rgba(255, 255, 255, 0.55); font-size: 12px; letter-spacing: 1px; list-style: none; }
.menu.el-menu--collapse .menu-group { margin: 10px 16px; padding: 0; height: 1px; background: rgba(255, 255, 255, 0.2); }
.menu :deep(.el-menu-item.is-active) { background: var(--app-sider-active-bg); font-weight: 500; }
.content { flex: 1; min-width: 0; padding: 16px; overflow: auto; }
</style>
