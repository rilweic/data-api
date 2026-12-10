<script setup lang="ts">
import type { Workspace } from '@data-api/shared'
import { ElMessage, ElMessageBox } from 'element-plus'
import { reactive, ref, watch } from 'vue'
import { consoleApi } from '@/api'
import { useSessionStore } from '@/stores/session'

interface Member {
  id: number
  userId: number
  username: string
  displayName?: string
  role: string
}

const session = useSessionStore()
const members = ref<Member[]>([])
const loading = ref(false)
const saving = ref(false)
const workspaceForm = reactive({ code: '', name: '', description: '' })
const userForm = reactive({ username: '', password: '', displayName: '', email: '' })
const memberForm = reactive({ username: '', role: 'VIEWER' })

async function loadMembers() {
  if (!session.currentWorkspaceId) {
    members.value = []
    return
  }
  loading.value = true
  try {
    const { data } = await consoleApi.get(`/v1/workspaces/${session.currentWorkspaceId}/members`)
    members.value = data.data || []
  } finally {
    loading.value = false
  }
}

async function createWorkspace() {
  if (!workspaceForm.code.trim() || !workspaceForm.name.trim()) {
    ElMessage.warning('请填写空间编码和名称')
    return
  }
  saving.value = true
  try {
    await consoleApi.post('/v1/workspaces', workspaceForm)
    ElMessage.success('工作空间已创建')
    Object.assign(workspaceForm, { code: '', name: '', description: '' })
    await session.load()
  } finally {
    saving.value = false
  }
}

async function createUser() {
  if (!userForm.username.trim() || userForm.password.length < 8) {
    ElMessage.warning('请填写用户名，密码至少 8 位')
    return
  }
  saving.value = true
  try {
    await consoleApi.post('/v1/users', userForm)
    ElMessage.success('用户已创建，可将用户名添加到工作空间')
    Object.assign(userForm, { username: '', password: '', displayName: '', email: '' })
  } finally {
    saving.value = false
  }
}

async function addMember() {
  if (!session.currentWorkspaceId || !memberForm.username.trim()) return
  saving.value = true
  try {
    await consoleApi.post(`/v1/workspaces/${session.currentWorkspaceId}/members`, memberForm)
    ElMessage.success('成员角色已保存')
    memberForm.username = ''
    await loadMembers()
  } finally {
    saving.value = false
  }
}

async function removeMember(member: Member) {
  await ElMessageBox.confirm(
    `确定将 ${member.displayName || member.username} 移出当前工作空间吗？`,
    '移除成员',
    { type: 'warning', confirmButtonText: '移除', cancelButtonText: '取消' },
  )
  await consoleApi.delete(`/v1/workspaces/${session.currentWorkspaceId}/members/${member.userId}`)
  ElMessage.success('成员已移除')
  await loadMembers()
}

watch(() => session.currentWorkspaceId, loadMembers, { immediate: true })
</script>

<template>
  <div class="workspace-page">
    <el-card shadow="never">
      <template #header>工作空间</template>
      <el-table :data="session.workspaces" highlight-current-row @row-click="(row: Workspace) => session.setWorkspace(row.id)">
        <el-table-column prop="code" label="编码" min-width="130" />
        <el-table-column prop="name" label="名称" min-width="160" />
        <el-table-column prop="description" label="说明" min-width="200" />
        <el-table-column prop="status" label="状态" width="100" />
      </el-table>
      <el-form v-if="session.isSuperAdmin" :model="workspaceForm" inline style="margin-top: 16px">
        <el-form-item label="空间编码"><el-input v-model="workspaceForm.code" placeholder="crm" /></el-form-item>
        <el-form-item label="空间名称"><el-input v-model="workspaceForm.name" placeholder="客户域" /></el-form-item>
        <el-form-item label="说明"><el-input v-model="workspaceForm.description" /></el-form-item>
        <el-form-item class="form-actions"><el-button type="primary" :loading="saving" @click="createWorkspace">创建空间</el-button></el-form-item>
      </el-form>
    </el-card>

    <el-card shadow="never">
      <template #header>{{ session.currentWorkspace?.name || '当前空间' }} · 成员与角色</template>
      <el-form v-if="session.canManageCurrentWorkspace" :model="memberForm" inline>
        <el-form-item label="用户名"><el-input v-model="memberForm.username" placeholder="已注册用户名" /></el-form-item>
        <el-form-item label="角色">
          <el-select v-model="memberForm.role" style="width: 210px">
            <el-option value="WORKSPACE_ADMIN" label="空间管理员" />
            <el-option value="API_DEVELOPER" label="API 开发者" />
            <el-option value="VIEWER" label="只读成员" />
          </el-select>
        </el-form-item>
        <el-form-item class="form-actions"><el-button type="primary" :loading="saving" @click="addMember">添加或更新成员</el-button></el-form-item>
      </el-form>
      <el-table v-loading="loading" :data="members" empty-text="暂无成员或无权查看">
        <el-table-column prop="username" label="用户名" min-width="150" />
        <el-table-column prop="displayName" label="姓名" min-width="150" />
        <el-table-column prop="role" label="角色" min-width="170" />
        <el-table-column label="操作" width="100">
          <template #default="{ row }"><el-button v-if="session.canManageCurrentWorkspace" link type="danger" @click="removeMember(row)">移除</el-button></template>
        </el-table-column>
      </el-table>
    </el-card>

    <el-card v-if="session.isSuperAdmin" shadow="never">
      <template #header>注册平台用户</template>
      <el-form :model="userForm" inline>
        <el-form-item label="用户名"><el-input v-model="userForm.username" /></el-form-item>
        <el-form-item label="姓名"><el-input v-model="userForm.displayName" /></el-form-item>
        <el-form-item label="邮箱"><el-input v-model="userForm.email" /></el-form-item>
        <el-form-item label="初始密码"><el-input v-model="userForm.password" type="password" show-password /></el-form-item>
        <el-form-item class="form-actions"><el-button type="primary" :loading="saving" @click="createUser">创建用户</el-button></el-form-item>
      </el-form>
    </el-card>
  </div>
</template>

<style scoped>
.workspace-page { display: flex; flex-direction: column; gap: 16px; }
.el-form-inline { row-gap: 8px; }
.form-actions { margin-left: auto; }
@media (max-width: 720px) {
  .form-actions { margin-left: 0; }
}
</style>
