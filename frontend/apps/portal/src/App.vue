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
import { ElMessage } from 'element-plus'
import { onMounted, reactive, ref } from 'vue'

const portalApi = createApiClient('/portal-api', 'data_api_portal_token')
const loggedIn = ref(Boolean(localStorage.getItem('data_api_portal_token')))
const loginForm = reactive({ username: 'admin', password: '' })
const activeTab = ref('catalog')

const keyword = ref('')
const catalog = ref<CatalogItem[]>([])
const apps = ref<ConsumerAppItem[]>([])
const selectedApp = ref<ConsumerAppItem | null>(null)
const credentials = ref<AppCredentialItem[]>([])
const subscriptions = ref<SubscriptionItem[]>([])

const docDrawer = ref(false)
const currentDoc = ref<ApiDocBundle | null>(null)
const snippetLang = ref<'curl' | 'python' | 'java'>('curl')

const applyDialog = ref(false)
const applyForm = reactive({ appId: undefined as number | undefined, apiVersionId: 0, requestedQps: 10, requestedDailyQuota: 5000, applyReason: '' })

const createAppDialog = ref(false)
const appForm = reactive({ appCode: '', name: '', department: '', description: '' })

const secretDialog = ref(false)
const issuedCred = ref<IssuedCredentialView | null>(null)

async function login() {
  const { data } = await portalApi.post('/auth/login', loginForm)
  localStorage.setItem('data_api_portal_token', data.data.token)
  loggedIn.value = true
  ElMessage.success('登录开发者门户成功')
  await loadAll()
}

function logout() {
  localStorage.removeItem('data_api_portal_token')
  loggedIn.value = false
}

async function loadAll() {
  if (!loggedIn.value) return
  const [cRes, aRes, sRes] = await Promise.all([
    portalApi.get('/v1/catalog', { params: keyword.value ? { keyword: keyword.value } : {} }),
    portalApi.get('/v1/apps'),
    portalApi.get('/v1/subscriptions'),
  ])
  catalog.value = cRes.data.data || []
  apps.value = aRes.data.data || []
  subscriptions.value = sRes.data.data || []
  if (!applyForm.appId && apps.value.length > 0) applyForm.appId = apps.value[0].id
}

async function openDocs(item: CatalogItem) {
  const { data } = await portalApi.get(`/v1/catalog/versions/${item.apiVersionId}/openapi`)
  currentDoc.value = data.data
  docDrawer.value = true
}

function openApply(item: CatalogItem) {
  applyForm.apiVersionId = item.apiVersionId
  applyDialog.value = true
}

async function submitApply() {
  if (!applyForm.appId) {
    ElMessage.warning('请先在「我的应用与凭证」中创建一个应用')
    return
  }
  await portalApi.post('/v1/subscriptions', applyForm)
  ElMessage.success('版本订阅申请已提交')
  applyDialog.value = false
  await loadAll()
}

async function createApp() {
  await portalApi.post('/v1/apps', appForm)
  ElMessage.success('应用创建成功')
  createAppDialog.value = false
  await loadAll()
}

async function selectApp(app: ConsumerAppItem) {
  selectedApp.value = app
  const { data } = await portalApi.get(`/v1/apps/${app.id}/credentials`)
  credentials.value = data.data || []
}

async function issueCredential() {
  if (!selectedApp.value) return
  const { data } = await portalApi.post(`/v1/apps/${selectedApp.value.id}/credentials`)
  issuedCred.value = data.data
  secretDialog.value = true
  await selectApp(selectedApp.value)
}

async function revokeCred(cred: AppCredentialItem) {
  await portalApi.post(`/v1/credentials/${cred.id}/revoke`)
  ElMessage.warning(`凭证 ${cred.appKey} 已吊销，签发的 JWT 将在 SLA 内失效`)
  if (selectedApp.value) await selectApp(selectedApp.value)
}

onMounted(loadAll)
</script>

<template>
  <div v-if="!loggedIn" class="portal-login">
    <el-card style="width: 400px" shadow="never">
      <h2 style="margin: 0 0 16px">数据服务开放门户 · 登录</h2>
      <el-form :model="loginForm" label-position="top" @submit.prevent="login">
        <el-form-item label="账号"><el-input v-model="loginForm.username" size="large" /></el-form-item>
        <el-form-item label="密码"><el-input v-model="loginForm.password" type="password" show-password size="large" /></el-form-item>
        <el-button type="primary" native-type="submit" size="large" style="width: 100%">登录门户</el-button>
      </el-form>
    </el-card>
  </div>

  <div v-else class="portal-layout">
    <header class="portal-header">
      <div class="brand">
        <span class="logo">API</span>
        <span class="brand-name">数据服务开放门户</span>
      </div>
      <el-menu :default-active="activeTab" mode="horizontal" :ellipsis="false" @select="(k: string) => (activeTab = k)">
        <el-menu-item index="catalog">API 开放市场</el-menu-item>
        <el-menu-item index="apps">我的应用与凭证</el-menu-item>
        <el-menu-item index="subscriptions">我的版本订阅与配额</el-menu-item>
      </el-menu>
      <div style="margin-left: auto">
        <el-button link @click="logout">退出登录</el-button>
      </div>
    </header>

    <main class="portal-content">
      <el-card v-if="activeTab === 'catalog'" shadow="never">
        <template #header>
          <div class="bar">
            <span>已发布 Data API 市场（按具体版本订阅，互不越权）</span>
            <div style="display: flex; gap: 8px">
              <el-input v-model="keyword" placeholder="搜索接口名称或路径" clearable style="width: 240px" @keyup.enter="loadAll" />
              <el-button type="primary" @click="loadAll">搜索</el-button>
            </div>
          </div>
        </template>
        <el-table :data="catalog" empty-text="暂无已发布接口">
          <el-table-column prop="name" label="接口名称" min-width="160" />
          <el-table-column prop="versionTag" label="版本" width="80">
            <template #default="{ row }"><el-tag>{{ row.versionTag }}</el-tag></template>
          </el-table-column>
          <el-table-column prop="httpMethod" label="方法" width="80" />
          <el-table-column prop="fullPath" label="调用路径" min-width="240">
            <template #default="{ row }"><code>{{ row.fullPath }}</code></template>
          </el-table-column>
          <el-table-column prop="accessLevel" label="审批模式" width="110" />
          <el-table-column label="操作" width="200">
            <template #default="{ row }">
              <el-button link type="primary" @click="openDocs(row)">OpenAPI 文档</el-button>
              <el-button link type="success" @click="openApply(row)">申请订阅</el-button>
            </template>
          </el-table-column>
        </el-table>
      </el-card>

      <template v-else-if="activeTab === 'apps'">
        <el-card shadow="never">
          <template #header>
            <div class="bar">
              <span>我的 Consumer App（点击行管理密钥轮换）</span>
              <el-button type="primary" @click="createAppDialog = true">注册应用</el-button>
            </div>
          </template>
          <el-table :data="apps" class="clickable" @row-click="selectApp" empty-text="暂无应用">
            <el-table-column prop="appCode" label="应用编码" width="160" />
            <el-table-column prop="name" label="应用名称" min-width="180" />
            <el-table-column prop="department" label="所属部门" width="140" />
            <el-table-column prop="status" label="状态" width="100">
              <template #default="{ row }"><el-tag type="success">{{ row.status }}</el-tag></template>
            </el-table-column>
          </el-table>
        </el-card>

        <el-card v-if="selectedApp" shadow="never" style="margin-top: 16px">
          <template #header>
            <div class="bar">
              <span>凭证列表 — {{ selectedApp.name }}（支持最多 2 组并存无感轮换）</span>
              <el-button type="primary" plain @click="issueCredential">签发新密钥对</el-button>
            </div>
          </template>
          <el-table :data="credentials" empty-text="暂无凭证">
            <el-table-column prop="appKey" label="AppKey" min-width="220">
              <template #default="{ row }"><code>{{ row.appKey }}</code></template>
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
        </el-card>
      </template>

      <el-card v-else shadow="never">
        <template #header>我的版本级订阅与配额（Subscription）</template>
        <el-table :data="subscriptions" empty-text="暂无订阅">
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
          <el-table-column prop="approvedQps" label="核定 QPS" width="100" />
          <el-table-column prop="approvedDailyQuota" label="日配额" width="110" />
          <el-table-column prop="approvedMonthlyQuota" label="月配额" width="120" />
        </el-table>
      </el-card>
    </main>
  </div>

  <el-drawer v-model="docDrawer" title="OpenAPI 3.0.3 契约与调用示例" size="55%">
    <div v-if="currentDoc">
      <el-descriptions :column="2" border style="margin-bottom: 16px">
        <el-descriptions-item label="方法">{{ currentDoc.httpMethod }}</el-descriptions-item>
        <el-descriptions-item label="路径"><code>{{ currentDoc.fullPath }}</code></el-descriptions-item>
      </el-descriptions>
      <el-tabs v-model="snippetLang">
        <el-tab-pane label="curl (Bearer JWT)" name="curl"><pre class="code-box">{{ currentDoc.codeSnippets.curl }}</pre></el-tab-pane>
        <el-tab-pane label="Python (HMAC-SHA256)" name="python"><pre class="code-box">{{ currentDoc.codeSnippets.python }}</pre></el-tab-pane>
        <el-tab-pane label="Java (HMAC-SHA256)" name="java"><pre class="code-box">{{ currentDoc.codeSnippets.java }}</pre></el-tab-pane>
      </el-tabs>
      <h4 style="margin: 16px 0 8px">OpenAPI 3.0.3 JSON</h4>
      <pre class="code-box">{{ currentDoc.openApiJson }}</pre>
    </div>
  </el-drawer>

  <el-dialog v-model="applyDialog" title="申请 API 版本订阅" width="460px">
    <el-form :model="applyForm" label-width="110px">
      <el-form-item label="选择应用">
        <el-select v-model="applyForm.appId" style="width: 100%">
          <el-option v-for="a in apps" :key="a.id" :value="a.id" :label="`${a.name} (${a.appCode})`" />
        </el-select>
      </el-form-item>
      <el-form-item label="期望 QPS"><el-input-number v-model="applyForm.requestedQps" :min="1" /></el-form-item>
      <el-form-item label="期望日配额"><el-input-number v-model="applyForm.requestedDailyQuota" :min="100" :step="1000" /></el-form-item>
      <el-form-item label="申请用途"><el-input v-model="applyForm.applyReason" type="textarea" :rows="2" /></el-form-item>
    </el-form>
    <template #footer>
      <el-button @click="applyDialog = false">取消</el-button>
      <el-button type="primary" @click="submitApply">提交申请</el-button>
    </template>
  </el-dialog>

  <el-dialog v-model="createAppDialog" title="注册 Consumer App" width="460px">
    <el-form :model="appForm" label-width="100px">
      <el-form-item label="应用编码"><el-input v-model="appForm.appCode" placeholder="如 bi_report_app" /></el-form-item>
      <el-form-item label="应用名称"><el-input v-model="appForm.name" placeholder="如 BI 报表服务" /></el-form-item>
      <el-form-item label="所属部门"><el-input v-model="appForm.department" /></el-form-item>
      <el-form-item label="描述"><el-input v-model="appForm.description" /></el-form-item>
    </el-form>
    <template #footer>
      <el-button @click="createAppDialog = false">取消</el-button>
      <el-button type="primary" @click="createApp">创建</el-button>
    </template>
  </el-dialog>

  <el-dialog v-model="secretDialog" title="新密钥已签发（AppSecret 仅展示这一次！）" width="540px">
    <el-alert type="warning" :closable="false" title="请立即妥善保存 AppSecret，关闭弹窗后系统将永不再展示明文。" style="margin-bottom: 12px" />
    <el-descriptions v-if="issuedCred" :column="1" border>
      <el-descriptions-item label="AppKey"><code>{{ issuedCred.appKey }}</code></el-descriptions-item>
      <el-descriptions-item label="AppSecret"><code>{{ issuedCred.appSecretOnce }}</code></el-descriptions-item>
    </el-descriptions>
  </el-dialog>
</template>

<style scoped>
.portal-login {
  min-height: 100vh; display: flex; align-items: center; justify-content: center;
  background: linear-gradient(135deg, #f0f3f8 0%, #e6f4ff 100%);
}
.portal-layout { display: flex; flex-direction: column; height: 100%; }
.portal-header {
  display: flex; align-items: center; gap: 32px; height: var(--app-header-height);
  padding: 0 24px; background: #fff; box-shadow: 0 1px 4px rgba(0, 21, 41, 0.08);
}
.brand { display: flex; align-items: center; gap: 10px; }
.logo {
  display: inline-flex; align-items: center; justify-content: center; width: 32px; height: 32px;
  border-radius: 8px; font-weight: 700; font-size: 12px; color: #fff;
  background: linear-gradient(135deg, #4096ff, #1677ff);
}
.brand-name { font-size: 17px; font-weight: 600; color: var(--el-text-color-primary); }
.portal-header :deep(.el-menu--horizontal) { border-bottom: none; height: 56px; }
.portal-content { flex: 1; padding: 20px 24px; max-width: 1280px; width: 100%; margin: 0 auto; box-sizing: border-box; }
.bar { display: flex; justify-content: space-between; align-items: center; }
.code-box {
  max-height: 280px; overflow: auto; padding: 12px; background: #fafafa;
  border: 1px solid #f0f0f0; border-radius: 6px; font-size: 12px; line-height: 1.5;
}
</style>
