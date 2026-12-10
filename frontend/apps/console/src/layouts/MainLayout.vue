<script setup lang="ts">
import { ArrowDown, Coin, Compass, Connection, DArrowLeft, DArrowRight, DataBoard, Document, Histogram, Key, Menu as MenuIcon, Tickets, User } from '@element-plus/icons-vue'
import { computed, onMounted, ref, watch, type Component } from 'vue'
import { storeToRefs } from 'pinia'
import { useRoute, useRouter } from 'vue-router'
import { consoleApi } from '@/api'
import { useSessionStore } from '@/stores/session'
import { usePersistentFlag } from '@/composables/usePersistentFlag'

const route = useRoute()
const router = useRouter()
const { value: collapsed, toggle: toggleCollapsed } = usePersistentFlag('data-api-sider-collapsed')
const mobileNavOpen = ref(false)
const session = useSessionStore()
const { currentWorkspaceId } = storeToRefs(session)
const displayName = computed(() => session.user?.displayName || session.user?.username || '用户')
const roleLabels: Record<string, string> = {
  SUPER_ADMIN: '超级管理员', WORKSPACE_ADMIN: '空间管理员', API_DEVELOPER: 'API 开发者', VIEWER: '只读成员', NONE: '空间成员',
}
const roleName = computed(() => {
  if (!session.isSuperAdmin && !session.workspaces.length) return '开发者'
  return roleLabels[session.currentWorkspaceRole] || '空间成员'
})

onMounted(() => {
  if (!session.loaded) session.load()
})

const title = computed(() => (route.meta.title as string) ?? '')
const activeMenu = computed(() => route.path)

const menuGroups = computed(() => {
  const groups: { title: string; items: { path: string; title: string; icon: Component }[] }[] = [
    {
      title: '开放能力',
      items: [{ path: '/catalog', title: 'API 开放市场', icon: Compass }],
    },
    {
      title: '应用与授权',
      items: [
        { path: '/apps', title: '我的应用与凭证', icon: Key },
        { path: '/subscriptions', title: '我的版本订阅与配额', icon: Tickets },
      ],
    },
  ]
  if (!session.currentWorkspaceId) return groups
  groups.push(
    {
      title: '空间管理',
      items: [
        { path: '/dashboard', title: '概览', icon: DataBoard },
        { path: '/workspaces', title: '空间与成员', icon: User },
      ],
    },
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
        ...(session.canManageCurrentWorkspace ? [{ path: '/governance', title: '流量治理与审批', icon: Histogram }] : []),
        { path: '/access-logs', title: '调用日志审计', icon: Document },
      ],
    },
  )
  return groups
})

function toggle() {
  if (window.innerWidth <= 768) {
    mobileNavOpen.value = false
    return
  }
  toggleCollapsed()
}

function changeWorkspace(id: number) {
  session.setWorkspace(id)
  if (route.meta.requiresWorkspaceAdmin && !session.canManageCurrentWorkspace) router.replace('/dashboard')
}

watch(() => route.path, () => {
  mobileNavOpen.value = false
})

async function logout() {
  try {
    await consoleApi.post('/auth/logout')
  } catch {
    // ignore network/session errors during logout cleanup
  } finally {
    localStorage.removeItem('data_api_console_token')
    session.clear()
    router.replace('/login')
  }
}
</script>

<template>
  <div class="layout">
    <header class="header">
      <button
        type="button"
        class="mobile-nav-toggle"
        aria-label="打开导航菜单"
        aria-controls="app-navigation"
        :aria-expanded="mobileNavOpen"
        @click="mobileNavOpen = true"
      >
        <el-icon><MenuIcon /></el-icon>
      </button>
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
        <el-select
          v-if="session.workspaces.length"
          :model-value="currentWorkspaceId"
          size="default"
          class="workspace-select"
          aria-label="切换工作空间"
          placeholder="选择工作空间"
          @change="changeWorkspace"
        >
          <el-option v-for="workspace in session.workspaces" :key="workspace.id" :value="workspace.id"
            :label="`${workspace.code} · ${workspace.name}`" />
        </el-select>
        <el-dropdown trigger="click">
          <button type="button" class="user" aria-label="打开用户菜单">
            <span class="avatar">{{ displayName.slice(0, 1).toUpperCase() }}</span>
            <span class="user-name">{{ displayName }}</span>
            <span class="role">{{ roleName }}</span>
            <el-icon class="caret"><ArrowDown /></el-icon>
          </button>
          <template #dropdown>
            <el-dropdown-menu>
              <el-dropdown-item @click="logout">退出登录</el-dropdown-item>
            </el-dropdown-menu>
          </template>
        </el-dropdown>
      </div>
    </header>

    <div class="body">
      <aside id="app-navigation" class="sider" :class="{ collapsed, 'mobile-open': mobileNavOpen }" aria-label="主导航">
        <button
          type="button"
          class="collapse"
          :title="collapsed ? '展开菜单' : '收起菜单'"
          :aria-label="collapsed ? '展开菜单' : '收起菜单'"
          @click="toggle"
        >
          <el-icon><component :is="collapsed ? DArrowRight : DArrowLeft" /></el-icon>
        </button>
        <el-menu :default-active="activeMenu" :collapse="collapsed && !mobileNavOpen" :collapse-transition="false" router class="menu">
          <template v-for="group in menuGroups" :key="group.title">
            <li v-if="group.title" class="menu-group">
              <span v-if="!collapsed || mobileNavOpen">{{ group.title }}</span>
            </li>
            <el-menu-item v-for="item in group.items" :key="item.path" :index="item.path">
              <el-icon><component :is="item.icon" /></el-icon>
              <template #title>{{ item.title }}</template>
            </el-menu-item>
          </template>
        </el-menu>
      </aside>
      <button v-if="mobileNavOpen" type="button" class="nav-backdrop" aria-label="关闭导航菜单" @click="mobileNavOpen = false" />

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
.brand { display: flex; align-items: center; gap: 12px; min-width: 0; }
.logo {
  display: inline-flex; align-items: center; justify-content: center; width: 32px; height: 32px;
  border-radius: 8px; color: #fff; background: linear-gradient(135deg, #4096ff, #1677ff);
}
.brand-name { font-size: 18px; font-weight: 600; color: var(--el-text-color-primary); }
.divider { width: 1px; height: 16px; background: var(--el-border-color); }
.page-title { color: var(--el-text-color-regular); }
.tools { display: flex; align-items: center; gap: 12px; min-width: 0; }
.workspace-select { width: 200px; }
.user {
  display: inline-flex; align-items: center; gap: 8px; height: 36px; padding: 0 12px;
  border: 1px solid var(--el-border-color-light); border-radius: 6px; cursor: pointer;
  color: var(--el-text-color-primary); background: #fff; font: inherit;
}
.user:hover { border-color: var(--el-color-primary-light-5); background: var(--el-color-primary-light-9); }
.user-name { max-width: 140px; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.avatar {
  display: inline-flex; align-items: center; justify-content: center; width: 22px; height: 22px;
  border-radius: 50%; font-size: 12px; color: #fff; background: var(--el-color-primary);
}
.role {
  padding: 0 6px; font-size: 12px; line-height: 20px; color: #d4380d;
  background: #fff2e8; border: 1px solid #ffbb96; border-radius: 4px;
}
.caret { color: var(--el-text-color-secondary); }
.body { flex: 1; display: flex; min-height: 0; }
.sider { flex: none; width: 220px; background: var(--app-sider-bg); transition: width 0.2s; overflow-y: auto; overflow-x: hidden; }
.sider.collapsed { width: 64px; }
.collapse {
  display: flex; justify-content: flex-end; width: 100%; padding: 16px 20px 8px;
  border: 0; color: rgba(255, 255, 255, 0.85); background: transparent; cursor: pointer;
}
.sider.collapsed .collapse { justify-content: center; padding: 16px 0 8px; }
.collapse:hover { color: #fff; background: rgba(255, 255, 255, 0.06); }
.menu {
  --el-menu-bg-color: transparent; --el-menu-text-color: rgba(255, 255, 255, 0.9);
  --el-menu-hover-text-color: #fff; --el-menu-active-color: #fff;
  --el-menu-hover-bg-color: var(--app-sider-hover-bg);
  --el-menu-item-height: 52px; --el-menu-item-font-size: 15px; border-right: none;
}
.menu :deep(.el-menu-item) { padding-left: 24px !important; }
.menu-group { margin-top: 14px; padding: 6px 24px; color: rgba(255, 255, 255, 0.78); font-size: 12px; letter-spacing: 1px; list-style: none; }
.menu.el-menu--collapse .menu-group { margin: 10px 16px; padding: 0; height: 1px; background: rgba(255, 255, 255, 0.2); }
.menu :deep(.el-menu-item.is-active) { background: var(--app-sider-active-bg); font-weight: 500; }
.content { flex: 1; min-width: 0; padding: 16px; overflow: auto; }
.mobile-nav-toggle, .nav-backdrop { display: none; }

@media (max-width: 768px) {
  .header { padding: 0 12px; gap: 8px; }
  .mobile-nav-toggle {
    display: inline-flex; align-items: center; justify-content: center; width: 34px; height: 34px;
    flex: none; border: 1px solid var(--el-border-color); border-radius: 6px; background: #fff; cursor: pointer;
  }
  .brand-name, .page-title, .divider, .tools .role { display: none; }
  .brand { gap: 0; }
  .tools { min-width: 0; }
  .user { max-width: 190px; padding: 0 8px; overflow: hidden; white-space: nowrap; }
  .tools .workspace-select { width: 140px; }
  .sider, .sider.collapsed {
    position: fixed; z-index: 31; left: 0; top: var(--app-header-height); bottom: 0;
    width: 220px; transform: translateX(-100%); transition: transform 0.2s;
  }
  .sider.mobile-open { transform: translateX(0); }
  .sider.collapsed .menu :deep(.el-menu-item) { padding-left: 24px !important; }
  .nav-backdrop {
    display: block; position: fixed; z-index: 30; inset: var(--app-header-height) 0 0;
    border: 0; background: rgba(0, 0, 0, 0.35);
  }
  .content { padding: 12px; }
}

@media (max-width: 520px) {
  .header { padding: 0 8px; }
  .tools { gap: 6px; }
  .tools .workspace-select { width: 116px; }
  .user { padding: 0 7px; }
  .user-name { display: none; }
  .content { padding: 8px; }
}
</style>
