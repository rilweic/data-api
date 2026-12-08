<script setup lang="ts">
import {
  createApiClient,
  type ApiDocBundle,
  type AppCredentialItem,
  type CatalogItem,
  type ConsumerAppItem,
  type IssuedCredentialView,
  type SubscriptionItem,
} from '@data-api/shared'
import { ArrowDown, Compass, CopyDocument, DArrowLeft, DArrowRight, Key, Plus, Search, Tickets } from '@element-plus/icons-vue'
import { ElMessage } from 'element-plus'
import { computed, onMounted, reactive, ref } from 'vue'

const portalApi = createApiClient('/portal-api', 'data_api_portal_token')
const loggedIn = ref(Boolean(localStorage.getItem('data_api_portal_token')))
const loginLoading = ref(false)
const loginForm = reactive({ username: 'admin', password: '' })
const userInfo = ref<{ displayName?: string; username?: string; platformRole?: string }>({})

const collapsed = ref(localStorage.getItem('data-api-portal-sider-collapsed') === '1')
const activeMenu = ref('catalog')

const menuGroups = [
  {
    title: '开放能力',
    items: [{ path: 'catalog', title: 'API 开放市场', icon: Compass }],
  },
  {
    title: '应用与授权',
    items: [
      { path: 'apps', title: '我的应用与凭证', icon: Key },
      { path: 'subscriptions', title: '我的版本订阅与配额', icon: Tickets },
    ],
  },
]

const pageTitle = computed(() => {
  for (const g of menuGroups) {
    const found = g.items.find((i) => i.path === activeMenu.value)
    if (found) return found.title
  }
  return ''
})

const roleText = computed(() => (userInfo.value.platformRole === 'SUPER_ADMIN' ? '管理员' : '开发者'))
const displayName = computed(() => userInfo.value.displayName || userInfo.value.username || '开发者')

const keyword = ref('')
const catalog = ref<CatalogItem[]>([])
const selectedCatalogItem = ref<CatalogItem | null>(null)
const catalogRightTab = ref<'docs' | 'apply'>('docs')
const currentDoc = ref<ApiDocBundle | null>(null)
const loadingDoc = ref(false)
const snippetLang = ref<'curl' | 'python' | 'java'>('curl')

const apps = ref<ConsumerAppItem[]>([])
const selectedApp = ref<ConsumerAppItem | null>(null)
const credentials = ref<AppCredentialItem[]>([])
const subscriptions = ref<SubscriptionItem[]>([])
const subFilter = ref<'ALL' | 'APPROVED' | 'PENDING' | 'REVOKED'>('ALL')

const showCreateAppPanel = ref(false)
const appForm = reactive({ appCode: '', name: '', department: '', description: '' })
const issuedCred = ref<IssuedCredentialView | null>(null)

const applyForm = reactive({
  appId: undefined as number | undefined,
  apiVersionId: 0,
  requestedQps: 10,
  requestedDailyQuota: 5000,
  applyReason: '',
})

const filteredSubs = computed(() => {
  if (subFilter.value === 'ALL') return subscriptions.value
  return subscriptions.value.filter((s) => s.status === subFilter.value)
})

function toggleSider() {
  collapsed.value = !collapsed.value
  localStorage.setItem('data-api-portal-sider-collapsed', collapsed.value ? '1' : '0')
}

async function copyText(text: string, label: string) {
  try {
    await navigator.clipboard.writeText(text)
    ElMessage.success(`${label} 已复制到剪贴板`)
  } catch {
    ElMessage.info(`请手动复制 ${label}`)
  }
}

async function login() {
  loginLoading.value = true
  try {
    const { data } = await portalApi.post('/auth/login', loginForm)
    localStorage.setItem('data_api_portal_token', data.data.token)
    userInfo.value = data.data.user || {}
    loggedIn.value = true
    ElMessage.success('登录开发者门户成功')
    await loadAll()
  } finally {
    loginLoading.value = false
  }
}

async function logout() {
  try {
    await portalApi.post('/auth/logout')
  } catch {
    // ignore expired session errors
  } finally {
    localStorage.removeItem('data_api_portal_token')
    loggedIn.value = false
    userInfo.value = {}
  }
}

async function loadAll() {
  if (!loggedIn.value) return
  try {
    const [meRes, cRes, aRes, sRes] = await Promise.all([
      portalApi.get('/auth/me'),
      portalApi.get('/v1/catalog', { params: keyword.value ? { keyword: keyword.value } : {} }),
      portalApi.get('/v1/apps'),
      portalApi.get('/v1/subscriptions'),
    ])
    userInfo.value = meRes.data.data || {}
    catalog.value = cRes.data.data || []
    apps.value = aRes.data.data || []
    subscriptions.value = sRes.data.data || []
    if (!applyForm.appId && apps.value.length > 0) applyForm.appId = apps.value[0].id
    if (catalog.value.length > 0) {
      const still = catalog.value.find((c) => c.apiVersionId === selectedCatalogItem.value?.apiVersionId)
      await selectCatalogItem(still || catalog.value[0])
    } else {
      selectedCatalogItem.value = null
      currentDoc.value = null
    }
    if (apps.value.length > 0) {
      const stillApp = apps.value.find((a) => a.id === selectedApp.value?.id)
      await selectApp(stillApp || apps.value[0])
    }
  } catch {
    if (!localStorage.getItem('data_api_portal_token')) {
      loggedIn.value = false
    }
  }
}

async function selectCatalogItem(item: CatalogItem) {
  selectedCatalogItem.value = item
  applyForm.apiVersionId = item.apiVersionId
  loadingDoc.value = true
  try {
    const { data } = await portalApi.get(`/v1/catalog/versions/${item.apiVersionId}/openapi`)
    currentDoc.value = data.data
  } finally {
    loadingDoc.value = false
  }
}

async function submitApply() {
  if (!applyForm.appId) {
    ElMessage.warning('请先在「我的应用与凭证」中创建一个应用')
    activeMenu.value = 'apps'
    showCreateAppPanel.value = true
    return
  }
  await portalApi.post('/v1/subscriptions', applyForm)
  ElMessage.success('版本订阅申请已提交')
  applyForm.applyReason = ''
  await loadAll()
}

async function createApp() {
  const { data } = await portalApi.post('/v1/apps', appForm)
  ElMessage.success('应用创建成功')
  showCreateAppPanel.value = false
  appForm.appCode = ''
  appForm.name = ''
  appForm.department = ''
  appForm.description = ''
  await loadAll()
  if (data.data?.id) {
    const created = apps.value.find((a) => a.id === data.data.id)
    if (created) await selectApp(created)
  }
}

async function selectApp(app: ConsumerAppItem) {
  selectedApp.value = app
  issuedCred.value = null
  const { data } = await portalApi.get(`/v1/apps/${app.id}/credentials`)
  credentials.value = data.data || []
}

async function issueCredential() {
  if (!selectedApp.value) return
  const { data } = await portalApi.post(`/v1/apps/${selectedApp.value.id}/credentials`)
  issuedCred.value = data.data
  ElMessage.success('新密钥对已签发，请立即在上方安全提示条复制保存 AppSecret')
  const credRes = await portalApi.get(`/v1/apps/${selectedApp.value.id}/credentials`)
  credentials.value = credRes.data.data || []
}

async function revokeCred(cred: AppCredentialItem) {
  await portalApi.post(`/v1/credentials/${cred.id}/revoke`)
  ElMessage.warning(`凭证 ${cred.appKey} 已吊销，签发的 JWT 将即时失效`)
  if (selectedApp.value) {
    const credRes = await portalApi.get(`/v1/apps/${selectedApp.value.id}/credentials`)
    credentials.value = credRes.data.data || []
  }
}

onMounted(loadAll)
</script>

<template>
  <!-- Unified Ant Design 5 Login Page matching Console -->
  <div v-if="!loggedIn" class="login-page">
    <el-card class="login-card" shadow="never">
      <div class="login-head">
        <span class="badge">DATA API PORTAL</span>
        <h2>数据服务平台 · 开发者门户</h2>
        <p>自助浏览 OpenAPI 契约、管理应用凭证与版本订阅配额</p>
      </div>
      <el-form :model="loginForm" label-position="top" @submit.prevent="login">
        <el-form-item label="账号">
          <el-input v-model="loginForm.username" placeholder="请输入用户名" size="large" />
        </el-form-item>
        <el-form-item label="密码">
          <el-input v-model="loginForm.password" type="password" show-password placeholder="请输入密码" size="large" />
        </el-form-item>
        <el-button type="primary" native-type="submit" :loading="loginLoading" size="large" style="width: 100%; margin-top: 8px">
          登录开发者门户
        </el-button>
      </el-form>
    </el-card>
  </div>

  <!-- Unified Ant Design 5 Shell matching Console (Zero Modals!) -->
  <div v-else class="layout">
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
        <span class="brand-name">数据服务开放门户</span>
        <span v-if="pageTitle" class="divider" />
        <span v-if="pageTitle" class="page-title">{{ pageTitle }}</span>
      </div>

      <div class="tools">
        <el-dropdown trigger="click">
          <span class="user">
            <span class="avatar">{{ displayName.slice(0, 1).toUpperCase() }}</span>
            {{ displayName }}
            <span class="role">{{ roleText }}</span>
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
        <div class="collapse" :title="collapsed ? '展开菜单' : '收起菜单'" @click="toggleSider">
          <el-icon><component :is="collapsed ? DArrowRight : DArrowLeft" /></el-icon>
        </div>
        <el-menu
          :default-active="activeMenu"
          :collapse="collapsed"
          :collapse-transition="false"
          class="menu"
          @select="(k: string) => (activeMenu = k)"
        >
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
        <!-- View 1: Split API Marketplace (Left Catalog + Right Inline Docs & Subscription Form) -->
        <div v-if="activeMenu === 'catalog'" class="split-workbench">
          <el-card shadow="never" class="master-pane">
            <template #header>
              <div class="bar">
                <span class="pane-title">已发布 API ({{ catalog.length }})</span>
              </div>
            </template>
            <div style="display: flex; gap: 6px; margin-bottom: 12px">
              <el-input v-model="keyword" placeholder="搜索接口名或路径" clearable :prefix-icon="Search" @keyup.enter="loadAll" />
              <el-button type="primary" @click="loadAll">搜索</el-button>
            </div>
            <div class="item-list">
              <div
                v-for="item in catalog"
                :key="item.apiVersionId"
                class="list-card"
                :class="{ active: selectedCatalogItem?.apiVersionId === item.apiVersionId }"
                @click="selectCatalogItem(item)"
              >
                <div class="list-card-top">
                  <span class="card-name">{{ item.name }}</span>
                  <el-tag size="small">{{ item.versionTag }}</el-tag>
                </div>
                <div class="list-card-meta">
                  <el-tag size="small" :type="item.httpMethod === 'GET' ? 'primary' : 'warning'">{{ item.httpMethod }}</el-tag>
                  <code class="path-ellipsis">{{ item.fullPath }}</code>
                </div>
              </div>
              <el-empty v-if="!catalog.length" description="暂无已发布接口" :image-size="64" />
            </div>
          </el-card>

          <el-card shadow="never" class="detail-pane" v-loading="loadingDoc">
            <template v-if="selectedCatalogItem">
              <div class="api-hero">
                <div>
                  <h3 style="margin: 0 0 6px">{{ selectedCatalogItem.name }} ({{ selectedCatalogItem.versionTag }})</h3>
                  <div style="display: flex; align-items: center; gap: 8px; flex-wrap: wrap">
                    <el-tag :type="selectedCatalogItem.httpMethod === 'GET' ? 'primary' : 'warning'">{{ selectedCatalogItem.httpMethod }}</el-tag>
                    <code>{{ selectedCatalogItem.fullPath }}</code>
                    <el-tag type="info">{{ selectedCatalogItem.accessLevel === 'OPEN' ? '自动审批' : '人工审批' }}</el-tag>
                  </div>
                </div>
                <el-button
                  v-if="catalogRightTab !== 'apply'"
                  type="primary"
                  @click="catalogRightTab = 'apply'"
                >
                  申请订阅此版本
                </el-button>
              </div>

              <el-tabs v-model="catalogRightTab" style="margin-top: 12px">
                <el-tab-pane label="OpenAPI 契约与调用示例" name="docs">
                  <div v-if="currentDoc">
                    <div class="bar" style="margin-bottom: 8px">
                      <el-radio-group v-model="snippetLang" size="small">
                        <el-radio-button value="curl">curl (Bearer JWT)</el-radio-button>
                        <el-radio-button value="python">Python (HMAC)</el-radio-button>
                        <el-radio-button value="java">Java (HMAC)</el-radio-button>
                      </el-radio-group>
                      <el-button
                        size="small"
                        plain
                        :icon="CopyDocument"
                        @click="copyText(currentDoc.codeSnippets[snippetLang], '调用代码')"
                      >
                        复制示例
                      </el-button>
                    </div>
                    <pre class="code-box">{{ currentDoc.codeSnippets[snippetLang] }}</pre>
                    <h4 style="margin: 16px 0 8px">OpenAPI 3.0.3 JSON</h4>
                    <pre class="code-box">{{ currentDoc.openApiJson }}</pre>
                  </div>
                </el-tab-pane>

                <el-tab-pane label="申请订阅此版本" name="apply">
                  <el-alert
                    type="info"
                    :closable="false"
                    style="margin-bottom: 16px"
                    :title="`订阅严格绑定至具体版本 ${selectedCatalogItem.versionTag}，后续新版本需单独申请授权。`"
                  />
                  <el-form :model="applyForm" label-position="top" style="max-width: 560px">
                    <el-form-item label="选择调用方应用（Consumer App）">
                      <el-select v-model="applyForm.appId" placeholder="请选择应用" style="width: 100%">
                        <el-option v-for="a in apps" :key="a.id" :value="a.id" :label="`${a.name} (${a.appCode})`" />
                      </el-select>
                    </el-form-item>
                    <div class="two-col">
                      <el-form-item label="期望 QPS（必须 > 0）">
                        <el-input-number v-model="applyForm.requestedQps" :min="1" style="width: 100%" />
                      </el-form-item>
                      <el-form-item label="期望日配额（必须 > 0）">
                        <el-input-number v-model="applyForm.requestedDailyQuota" :min="1" :step="1000" style="width: 100%" />
                      </el-form-item>
                    </div>
                    <el-form-item label="申请用途说明">
                      <el-input v-model="applyForm.applyReason" type="textarea" :rows="3" placeholder="说明调用场景与业务方" />
                    </el-form-item>
                    <el-button type="primary" @click="submitApply">提交版本订阅申请</el-button>
                  </el-form>
                </el-tab-pane>
              </el-tabs>
            </template>
            <el-empty v-else description="请从左侧选择已发布的 Data API 查看文档或申请订阅" :image-size="72" />
          </el-card>
        </div>

        <!-- View 2: Split Consumer Apps & Credential Rotation Workbench (Zero Modals!) -->
        <div v-else-if="activeMenu === 'apps'" class="split-workbench">
          <el-card shadow="never" class="master-pane">
            <template #header>
              <div class="bar">
                <span class="pane-title">我的应用 ({{ apps.length }})</span>
                <el-button type="primary" size="small" :icon="Plus" @click="showCreateAppPanel = !showCreateAppPanel">
                  {{ showCreateAppPanel ? '收起' : '注册应用' }}
                </el-button>
              </div>
            </template>

            <div v-if="showCreateAppPanel" class="inline-create-box">
              <el-form :model="appForm" label-position="top" size="small">
                <el-form-item label="应用编码"><el-input v-model="appForm.appCode" placeholder="bi_report_app" /></el-form-item>
                <el-form-item label="应用名称"><el-input v-model="appForm.name" placeholder="BI 报表服务" /></el-form-item>
                <el-form-item label="所属部门"><el-input v-model="appForm.department" placeholder="数据平台部" /></el-form-item>
                <el-form-item label="描述"><el-input v-model="appForm.description" /></el-form-item>
                <div style="display: flex; gap: 8px; justify-content: flex-end">
                  <el-button size="small" @click="showCreateAppPanel = false">取消</el-button>
                  <el-button type="primary" size="small" @click="createApp">立即创建</el-button>
                </div>
              </el-form>
            </div>

            <div class="item-list">
              <div
                v-for="app in apps"
                :key="app.id"
                class="list-card"
                :class="{ active: selectedApp?.id === app.id }"
                @click="selectApp(app)"
              >
                <div class="list-card-top">
                  <span class="card-name">{{ app.name }}</span>
                  <el-tag size="small" type="success">{{ app.status }}</el-tag>
                </div>
                <div class="list-card-meta">
                  <code>{{ app.appCode }}</code>
                  <span>{{ app.department || '-' }}</span>
                </div>
              </div>
              <el-empty v-if="!apps.length" description="点击右上角「注册应用」创建第一个调用方应用" :image-size="64" />
            </div>
          </el-card>

          <el-card shadow="never" class="detail-pane">
            <template v-if="selectedApp" #header>
              <div class="bar">
                <div>
                  <span class="pane-title">{{ selectedApp.name }}</span>
                  <span class="sub-hint"><code>{{ selectedApp.appCode }}</code> · 支持最多 2 组密钥并存无感轮换</span>
                </div>
                <el-button type="primary" :icon="Plus" @click="issueCredential">签发新密钥对</el-button>
              </div>
            </template>

            <template v-if="selectedApp">
              <!-- Inline One-Time Secret Banner (Replaces Blocking Modal!) -->
              <el-alert
                v-if="issuedCred"
                type="warning"
                show-icon
                closable
                style="margin-bottom: 16px"
                title="新密钥对已签发 — AppSecret 明文仅展示这一次，关闭提示或切换应用后永不再显示！"
                @close="issuedCred = null"
              >
                <div class="secret-inline-box">
                  <div class="secret-row">
                    <span>AppKey：<code>{{ issuedCred.appKey }}</code></span>
                    <el-button size="small" plain :icon="CopyDocument" @click="copyText(issuedCred.appKey, 'AppKey')">复制</el-button>
                  </div>
                  <div class="secret-row">
                    <span>AppSecret：<code>{{ issuedCred.appSecretOnce }}</code></span>
                    <el-button size="small" type="primary" plain :icon="CopyDocument" @click="copyText(issuedCred.appSecretOnce, 'AppSecret')">复制密钥</el-button>
                  </div>
                </div>
              </el-alert>

              <el-table :data="credentials" empty-text="暂无凭证，点击右上角「签发新密钥对」">
                <el-table-column prop="appKey" label="AppKey" min-width="240">
                  <template #default="{ row }">
                    <code>{{ row.appKey }}</code>
                    <el-button link type="primary" size="small" style="margin-left: 6px" @click="copyText(row.appKey, 'AppKey')">复制</el-button>
                  </template>
                </el-table-column>
                <el-table-column prop="status" label="状态" width="120">
                  <template #default="{ row }">
                    <el-tag :type="row.status === 'REVOKED' ? 'danger' : 'success'">{{ row.status }}</el-tag>
                  </template>
                </el-table-column>
                <el-table-column label="操作" width="140">
                  <template #default="{ row }">
                    <el-button v-if="row.status !== 'REVOKED'" link type="danger" @click="revokeCred(row)">吊销凭证</el-button>
                  </template>
                </el-table-column>
              </el-table>
            </template>
            <el-empty v-else description="请先在左侧选择或注册一个 Consumer App" :image-size="72" />
          </el-card>
        </div>

        <!-- View 3: Subscriptions & Quota Ledger -->
        <el-card v-else shadow="never">
          <template #header>
            <div class="bar">
              <span class="pane-title">我的版本级订阅与配额（Subscription）</span>
              <el-radio-group v-model="subFilter" size="small">
                <el-radio-button value="ALL">全部</el-radio-button>
                <el-radio-button value="APPROVED">已生效</el-radio-button>
                <el-radio-button value="PENDING">待审批</el-radio-button>
                <el-radio-button value="REVOKED">已吊销</el-radio-button>
              </el-radio-group>
            </div>
          </template>
          <el-table :data="filteredSubs" empty-text="暂无订阅记录">
            <el-table-column prop="appId" label="应用 ID" width="90" />
            <el-table-column prop="apiVersionId" label="API 版本 ID" width="110" />
            <el-table-column prop="versionTag" label="版本" width="80" />
            <el-table-column prop="status" label="审批状态" width="110">
              <template #default="{ row }">
                <el-tag :type="row.status === 'APPROVED' ? 'success' : row.status === 'PENDING' ? 'warning' : 'danger'">
                  {{ row.status }}
                </el-tag>
              </template>
            </el-table-column>
            <el-table-column prop="quotaMode" label="配额模式" width="100" />
            <el-table-column prop="approvedQps" label="核定 QPS" width="110">
              <template #default="{ row }">
                <el-tag v-if="row.status === 'APPROVED' && row.approvedQps == null" size="small" type="info">不限额</el-tag>
                <span v-else>{{ row.approvedQps ?? '-' }}</span>
              </template>
            </el-table-column>
            <el-table-column prop="approvedDailyQuota" label="日配额" width="120">
              <template #default="{ row }">
                <el-tag v-if="row.status === 'APPROVED' && row.approvedDailyQuota == null" size="small" type="info">不限额</el-tag>
                <span v-else>{{ row.approvedDailyQuota ?? '-' }}</span>
              </template>
            </el-table-column>
            <el-table-column prop="approvedMonthlyQuota" label="月配额" width="120">
              <template #default="{ row }">
                <el-tag v-if="row.status === 'APPROVED' && row.approvedMonthlyQuota == null" size="small" type="info">不限额</el-tag>
                <span v-else>{{ row.approvedMonthlyQuota ?? '-' }}</span>
              </template>
            </el-table-column>
            <el-table-column prop="approvalComment" label="审批备注" min-width="180" />
          </el-table>
        </el-card>
      </main>
    </div>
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
.login-head h2 { margin: 0 0 6px; font-size: 20px; font-weight: 600; }
.login-head p { margin: 0; font-size: 13px; color: var(--el-text-color-secondary); }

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

.split-workbench { display: grid; grid-template-columns: 330px minmax(0, 1fr); gap: 16px; align-items: start; }
.pane-title { font-weight: 600; font-size: 15px; }
.sub-hint { margin-left: 10px; font-size: 12px; color: var(--el-text-color-secondary); }
.bar { display: flex; justify-content: space-between; align-items: center; gap: 10px; flex-wrap: wrap; }
.item-list { display: flex; flex-direction: column; gap: 8px; max-height: calc(100vh - 230px); overflow-y: auto; }
.list-card {
  padding: 12px; border: 1px solid #edf0f5; border-radius: 8px; cursor: pointer; transition: all 0.15s;
}
.list-card:hover { border-color: #91caff; background: #f8fbff; }
.list-card.active { border-color: #1677ff; background: #e6f4ff; }
.list-card-top { display: flex; justify-content: space-between; align-items: center; gap: 8px; margin-bottom: 6px; }
.card-name { font-weight: 600; }
.list-card-meta { display: flex; align-items: center; gap: 8px; font-size: 12px; color: var(--el-text-color-secondary); }
.path-ellipsis { overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.api-hero { display: flex; justify-content: space-between; align-items: center; gap: 12px; flex-wrap: wrap; }
.inline-create-box {
  margin-bottom: 12px; padding: 12px; background: #f8fbff; border: 1px solid #bae0ff; border-radius: 8px;
}
.secret-inline-box { display: flex; flex-direction: column; gap: 8px; margin-top: 8px; }
.secret-row { display: flex; align-items: center; justify-content: space-between; gap: 12px; }
.two-col { display: grid; grid-template-columns: 1fr 1fr; gap: 0 16px; }
.code-box {
  max-height: 280px; overflow: auto; padding: 12px; background: #fafafa;
  border: 1px solid #f0f0f0; border-radius: 6px; font-size: 12px; line-height: 1.5;
}
</style>
