<script setup lang="ts">
import { ElMessage } from 'element-plus'
import { reactive, ref } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { consoleApi } from '@/api'
import { useSessionStore } from '@/stores/session'

const route = useRoute()
const router = useRouter()
const session = useSessionStore()
const loading = ref(false)
const form = reactive({ username: 'admin', password: '' })

async function submit() {
  if (loading.value) return
  if (!form.username.trim() || !form.password) {
    ElMessage.warning('请输入账号和密码')
    return
  }
  loading.value = true
  try {
    const { data } = await consoleApi.post('/auth/login', form)
    session.clear()
    localStorage.setItem('data_api_console_token', data.data.token)
    await session.load()
    ElMessage.success('登录成功')
    const fallback = session.currentWorkspaceId ? '/dashboard' : '/catalog'
    router.replace((route.query.redirect as string) || fallback)
  } finally {
    loading.value = false
  }
}
</script>

<template>
  <div class="login-page">
    <el-card class="login-card" shadow="never">
      <div class="login-head">
        <span class="badge">DATA API</span>
        <h1>数据服务平台</h1>
        <p>统一数据服务管理与开发者门户（MySQL / Elasticsearch）</p>
      </div>
      <el-form :model="form" label-position="top" @submit.prevent="submit">
        <el-form-item label="账号" required>
          <el-input v-model="form.username" placeholder="请输入用户名" autocomplete="username" size="large" />
        </el-form-item>
        <el-form-item label="密码" required>
          <el-input v-model="form.password" type="password" show-password placeholder="请输入密码" autocomplete="current-password" size="large" />
        </el-form-item>
        <el-button type="primary" native-type="submit" :loading="loading" size="large" style="width: 100%; margin-top: 8px">
          登录数据服务平台
        </el-button>
      </el-form>
    </el-card>
  </div>
</template>

<style scoped>
.login-page {
  min-height: 100vh; display: flex; align-items: center; justify-content: center;
  background: linear-gradient(135deg, #f0f3f8 0%, #e6f4ff 100%);
}
.login-card { width: 400px; padding: 12px 8px; }
.login-head { margin-bottom: 24px; }
.badge {
  display: inline-block; padding: 2px 8px; font-size: 12px; font-weight: 600;
  color: #1677ff; background: #e6f4ff; border-radius: 4px; margin-bottom: 10px;
}
.login-head h1 { margin: 0 0 6px; font-size: 22px; font-weight: 600; line-height: 1.4; }
.login-head p { margin: 0; font-size: 13px; color: var(--el-text-color-secondary); }
</style>
