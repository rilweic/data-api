import type { Workspace } from '@data-api/shared'
import { defineStore } from 'pinia'
import { consoleApi } from '@/api'

interface SessionUser {
  id: number
  username: string
  displayName?: string
  platformRole: string
  workspaceRoles?: Record<number, string>
}

export const useSessionStore = defineStore('console-session', {
  state: () => ({
    user: null as SessionUser | null,
    workspaces: [] as Workspace[],
    currentWorkspaceId: Number(localStorage.getItem('data-api-current-workspace')) || null as number | null,
    loaded: false,
  }),
  getters: {
    isSuperAdmin: (state) => state.user?.platformRole === 'SUPER_ADMIN',
    currentWorkspace: (state) => state.workspaces.find((workspace) => workspace.id === state.currentWorkspaceId) || null,
    currentWorkspaceRole(): string {
      return this.isSuperAdmin ? 'SUPER_ADMIN' : (this.currentWorkspaceId && this.user?.workspaceRoles?.[this.currentWorkspaceId]) || 'NONE'
    },
    canManageCurrentWorkspace(): boolean {
      return ['SUPER_ADMIN', 'WORKSPACE_ADMIN'].includes(this.currentWorkspaceRole)
    },
    canDevelopCurrentWorkspace(): boolean {
      return ['SUPER_ADMIN', 'WORKSPACE_ADMIN', 'API_DEVELOPER'].includes(this.currentWorkspaceRole)
    },
  },
  actions: {
    async load() {
      const [{ data: me }, { data: workspaceResponse }] = await Promise.all([
        consoleApi.get('/auth/me'),
        consoleApi.get('/v1/workspaces'),
      ])
      this.user = me.data
      this.workspaces = workspaceResponse.data || []
      if (!this.workspaces.some((workspace) => workspace.id === this.currentWorkspaceId)) {
        this.currentWorkspaceId = this.workspaces[0]?.id || null
      }
      if (this.currentWorkspaceId) localStorage.setItem('data-api-current-workspace', String(this.currentWorkspaceId))
      this.loaded = true
    },
    setWorkspace(id: number) {
      this.currentWorkspaceId = id
      localStorage.setItem('data-api-current-workspace', String(id))
    },
    clear() {
      this.user = null
      this.workspaces = []
      this.currentWorkspaceId = null
      this.loaded = false
      localStorage.removeItem('data-api-current-workspace')
    },
  },
})
