<script setup lang="ts">
import {
  createApiClient,
  type ApiDocBundle,
  type AppCredentialItem,
  type CatalogCategoryItem,
  type CatalogItem,
  type ConsumerAppItem,
  type IssuedCredentialView,
  type SubscriptionItem,
} from '@data-api/shared'
import {
  ArrowLeft,
  Box,
  Compass,
  CopyDocument,
  DArrowLeft,
  DArrowRight,
  DataAnalysis,
  Folder,
  Grid,
  Lock,
  Plus,
  Search,
  ShoppingCart,
  Star,
  User,
  Wallet,
} from '@element-plus/icons-vue'
import axios from 'axios'
import { ElMessage, ElMessageBox } from 'element-plus'
import { computed, onBeforeUnmount, onMounted, reactive, ref, type Component } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { usePersistentFlag } from '@/composables/usePersistentFlag'

const TOKEN_KEY = 'data_api_console_token'
const portalApi = createApiClient('/portal-api', TOKEN_KEY)
const loggedIn = ref(Boolean(localStorage.getItem(TOKEN_KEY)))

// Session & request sequence guards to eliminate cross-account / out-of-order response overwrites
let sessionGeneration = 0
let catalogRequestSequence = 0
let docRequestSequence = 0
let appRequestSequence = 0
let catalogAbort: AbortController | null = null
let accountAbort: AbortController | null = null
let docAbort: AbortController | null = null
let appAbort: AbortController | null = null

function isCurrentSession(generation: number, tokenSnapshot: string | null) {
  return generation === sessionGeneration
    && loggedIn.value
    && localStorage.getItem(TOKEN_KEY) === tokenSnapshot
}

function abortInFlightRequests() {
  catalogAbort?.abort()
  accountAbort?.abort()
  docAbort?.abort()
  appAbort?.abort()
  catalogAbort = null
  accountAbort = null
  docAbort = null
  appAbort = null
}

type DeveloperSection = 'catalog' | 'apps' | 'subscriptions'
const route = useRoute()
const router = useRouter()
const activeMenu = computed<DeveloperSection>(() => (route.meta.developerSection as DeveloperSection) || 'catalog')
const actionLoading = ref('')
const usage = ref<Record<number, {
  dayUsed: number | null; monthUsed: number | null; dayRemaining: number | null
  monthRemaining: number | null; dayResetDate: string; monthResetDate: string
}>>({})

// --- API Marketplace State ---
const { value: catSiderCollapsed, toggle: toggleCatSider } = usePersistentFlag('data-api-market-cat-collapsed')
const keyword = ref('')
const selectedCategory = ref('')
const accessFilter = ref<'ALL' | 'OPEN' | 'RESTRICTED'>('ALL')
const quickFilter = ref<'NONE' | 'OPEN_ONLY' | 'SUBSCRIBED_ONLY'>('NONE')
const sortBy = ref<'LATEST' | 'POPULAR'>('LATEST')
const catalogLoading = ref(false)
const catalogCategories = ref<CatalogCategoryItem[]>([])
const catalog = ref<CatalogItem[]>([])
const activeDetailItem = ref<CatalogItem | null>(null)
const currentDoc = ref<ApiDocBundle | null>(null)
const loadingDoc = ref(false)
const snippetLang = ref<'curl' | 'python' | 'java'>('curl')

const totalCatalogCount = computed(() => catalogCategories.value.reduce((sum, item) => sum + item.count, 0))

const subscribedVersionIds = computed(() => {
  const ids = new Set<number>()
  for (const sub of subscriptions.value) {
    if (['APPROVED', 'PENDING'].includes(sub.status)) {
      ids.add(sub.apiVersionId)
    }
  }
  return ids
})

const displayedCatalog = computed(() => {
  let items = [...catalog.value]
  if (quickFilter.value === 'OPEN_ONLY') {
    items = items.filter((item) => item.accessLevel === 'OPEN')
  } else if (quickFilter.value === 'SUBSCRIBED_ONLY') {
    items = items.filter((item) => subscribedVersionIds.value.has(item.apiVersionId))
  }
  if (accessFilter.value !== 'ALL') {
    items = items.filter((item) => item.accessLevel === accessFilter.value)
  }
  if (sortBy.value === 'POPULAR') {
    items.sort((a, b) => (b.subscriberCount || 0) - (a.subscriberCount || 0))
  }
  return items
})

const openApiSpec = computed(() => {
  if (!currentDoc.value) return null
  try {
    return JSON.parse(currentDoc.value.openApiJson) as Record<string, any>
  } catch {
    return null
  }
})
const docOperation = computed(() => {
  const paths = openApiSpec.value?.paths || {}
  const path = Object.values(paths)[0] as Record<string, any> | undefined
  return path ? Object.values(path)[0] as Record<string, any> : null
})
const docParameters = computed(() => {
  const parameters = (docOperation.value?.parameters || []).map((parameter: Record<string, any>) => ({
    name: parameter.name, in: parameter.in, required: Boolean(parameter.required),
    type: parameter.schema?.type || 'string', defaultValue: parameter.schema?.default,
    description: parameter.description || '-',
  }))
  const properties = docOperation.value?.requestBody?.content?.['application/json']?.schema?.properties || {}
  for (const [name, schema] of Object.entries<Record<string, any>>(properties)) {
    parameters.push({ name, in: 'body', required: false, type: schema.type || 'object', defaultValue: schema.default, description: '-' })
  }
  return parameters
})
const responseFields = computed(() => {
  const properties = docOperation.value?.responses?.['200']?.content?.['application/json']?.schema?.properties?.data?.items?.properties || {}
  return Object.entries<Record<string, any>>(properties).map(([name, schema]) => ({ name, type: schema.type || 'object', description: schema.description || '-' }))
})
const docErrors = computed(() => Object.entries<Record<string, any>>(docOperation.value?.responses || {})
  .filter(([status]) => status !== '200').map(([status, response]) => ({ status, description: response.description || '-' })))

const selectedSubscription = computed(() => subscriptions.value.find((subscription) =>
  subscription.apiVersionId === activeDetailItem.value?.apiVersionId && subscription.appId === applyForm.appId
  && ['PENDING', 'APPROVED'].includes(subscription.status)))

const apps = ref<ConsumerAppItem[]>([])
const selectedApp = ref<ConsumerAppItem | null>(null)
const credentials = ref<AppCredentialItem[]>([])
const subscriptions = ref<SubscriptionItem[]>([])
const subFilter = ref<'ALL' | 'APPROVED' | 'PENDING' | 'REVOKED' | 'REJECTED'>('ALL')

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

function categoryIcon(name?: string): Component {
  switch (name) {
    case '订单交易': return ShoppingCart
    case '用户会员': return User
    case '商品库存': return Box
    case '财务结算': return Wallet
    case '风控安全': return Lock
    case '运营分析': return DataAnalysis
    case '基础数据': return Grid
    default: return Folder
  }
}

function categoryColor(name?: string): string {
  switch (name) {
    case '订单交易': return '#1677ff'
    case '用户会员': return '#722ed1'
    case '商品库存': return '#13c2c2'
    case '财务结算': return '#fa8c16'
    case '风控安全': return '#f5222d'
    case '运营分析': return '#52c41a'
    case '基础数据': return '#2f54eb'
    default: return '#597ef7'
  }
}

function appLabel(id: number) {
  const app = apps.value.find((item) => item.id === id)
  return app ? `${app.name} (${app.appCode})` : `App #${id}`
}

function usageText(id: number, period: 'day' | 'month') {
  const item = usage.value[id]
  if (!item) return '用量暂不可用'
  const used = period === 'day' ? item.dayUsed : item.monthUsed
  const remaining = period === 'day' ? item.dayRemaining : item.monthRemaining
  if (used == null) return 'Redis 用量暂不可用'
  return `${used} 已用${remaining == null ? ' · 不限额' : ` · 剩余 ${remaining}`}`
}

async function copyText(text: string, label: string) {
  try {
    await navigator.clipboard.writeText(text)
    ElMessage.success(`${label} 已复制到剪贴板`)
  } catch {
    await ElMessageBox.alert(text, `手动复制 ${label}`, { confirmButtonText: '关闭', customClass: 'copy-fallback' })
  }
}

function resetSessionState() {
  sessionGeneration++
  catalogRequestSequence++
  docRequestSequence++
  appRequestSequence++
  abortInFlightRequests()
  actionLoading.value = ''
  catalogLoading.value = false
  loadingDoc.value = false
  selectedApp.value = null
  activeDetailItem.value = null
  currentDoc.value = null
  issuedCred.value = null
  credentials.value = []
  apps.value = []
  subscriptions.value = []
  catalog.value = []
  catalogCategories.value = []
  usage.value = {}
  applyForm.appId = undefined
}

async function loadCatalog() {
  if (!loggedIn.value) return
  const generation = sessionGeneration
  const tokenSnapshot = localStorage.getItem(TOKEN_KEY)
  const sequence = ++catalogRequestSequence
  catalogAbort?.abort()
  const controller = new AbortController()
  catalogAbort = controller

  const params: Record<string, string> = {}
  if (keyword.value.trim()) params.keyword = keyword.value.trim()
  if (selectedCategory.value) params.category = selectedCategory.value

  catalogLoading.value = true
  try {
    const [cRes, catRes] = await Promise.all([
      portalApi.get('/v1/catalog', { params, signal: controller.signal }),
      portalApi.get('/v1/catalog/categories', { signal: controller.signal }),
    ])
    if (sequence !== catalogRequestSequence || !isCurrentSession(generation, tokenSnapshot)) {
      return
    }
    catalog.value = cRes.data.data || []
    catalogCategories.value = catRes.data.data || []
  } catch (err) {
    if (!axios.isCancel(err)) {
      // handled by interceptor
    }
  } finally {
    if (sequence === catalogRequestSequence && generation === sessionGeneration) {
      catalogLoading.value = false
    }
  }
}

async function selectMarketCategory(catName: string) {
  quickFilter.value = 'NONE'
  activeDetailItem.value = null
  if (selectedCategory.value === catName) return
  selectedCategory.value = catName
  await loadCatalog()
}

async function selectQuickFilter(mode: 'OPEN_ONLY' | 'SUBSCRIBED_ONLY') {
  activeDetailItem.value = null
  quickFilter.value = quickFilter.value === mode ? 'NONE' : mode
  if (selectedCategory.value !== '') {
    selectedCategory.value = ''
    await loadCatalog()
  }
}

async function loadAll() {
  if (!loggedIn.value) return
  const generation = sessionGeneration
  const tokenSnapshot = localStorage.getItem(TOKEN_KEY)
  accountAbort?.abort()
  const controller = new AbortController()
  accountAbort = controller
  void loadCatalog()

  try {
    const [aRes, sRes] = await Promise.all([
      portalApi.get('/v1/apps', { signal: controller.signal }),
      portalApi.get('/v1/subscriptions', { signal: controller.signal }),
    ])
    if (!isCurrentSession(generation, tokenSnapshot)) return
    apps.value = aRes.data.data || []
    subscriptions.value = sRes.data.data || []
    if (!apps.value.some((a) => a.id === applyForm.appId)) {
      applyForm.appId = apps.value[0]?.id
    }
    if (apps.value.length > 0) {
      const stillApp = apps.value.find((a) => a.id === selectedApp.value?.id)
      await selectApp(stillApp || apps.value[0], true)
    } else {
      selectedApp.value = null
      credentials.value = []
    }
    if (!isCurrentSession(generation, tokenSnapshot)) return
    const usageEntries = await Promise.all(subscriptions.value
      .filter((subscription) => subscription.status === 'APPROVED')
      .map(async (subscription) => {
        try {
          const { data } = await portalApi.get(`/v1/subscriptions/${subscription.id}/usage`)
          return [subscription.id, data.data] as const
        } catch {
          return null
        }
      }))
    if (!isCurrentSession(generation, tokenSnapshot)) return
    usage.value = Object.fromEntries(usageEntries.filter((entry) => entry !== null))
  } catch (err) {
    if (axios.isCancel(err)) return
    if (!localStorage.getItem(TOKEN_KEY) && generation === sessionGeneration) {
      loggedIn.value = false
    }
  }
}

async function openCatalogDetail(item: CatalogItem) {
  const generation = sessionGeneration
  const tokenSnapshot = localStorage.getItem(TOKEN_KEY)
  const sequence = ++docRequestSequence
  docAbort?.abort()
  const controller = new AbortController()
  docAbort = controller

  activeDetailItem.value = item
  applyForm.apiVersionId = item.apiVersionId
  currentDoc.value = null
  loadingDoc.value = true
  try {
    const gatewayBaseUrl = import.meta.env.VITE_DATA_API_GATEWAY_URL || undefined
    const { data } = await portalApi.get(`/v1/catalog/versions/${item.apiVersionId}/openapi`, {
      params: gatewayBaseUrl ? { gatewayBaseUrl } : {},
      signal: controller.signal,
    })
    if (sequence === docRequestSequence && isCurrentSession(generation, tokenSnapshot)) {
      currentDoc.value = data.data
    }
  } catch (err) {
    if (!axios.isCancel(err)) {
      // handled by interceptor
    }
  } finally {
    if (sequence === docRequestSequence && generation === sessionGeneration) {
      loadingDoc.value = false
    }
  }
}

function backToMarket() {
  activeDetailItem.value = null
  currentDoc.value = null
}

async function submitApply() {
  if (!applyForm.appId) {
    ElMessage.warning('请先在「我的应用与凭证」中创建一个应用')
    await router.push('/apps')
    showCreateAppPanel.value = true
    return
  }
  if (activeDetailItem.value?.status === 'DEPRECATED') {
    ElMessage.warning('已废弃版本不接受新订阅，请选择新版本')
    return
  }
  if (selectedSubscription.value) {
    ElMessage.info('该应用已有此版本的订阅记录，无需重复申请')
    return
  }
  const generation = sessionGeneration
  const tokenSnapshot = localStorage.getItem(TOKEN_KEY)
  actionLoading.value = 'apply'
  try {
    await portalApi.post('/v1/subscriptions', applyForm)
    if (!isCurrentSession(generation, tokenSnapshot)) return
    ElMessage.success('版本订阅申请已提交')
    applyForm.applyReason = ''
    await loadAll()
  } finally {
    if (generation === sessionGeneration) actionLoading.value = ''
  }
}

async function createApp() {
  if (!appForm.appCode.trim() || !appForm.name.trim()) {
    ElMessage.warning('请填写应用编码和名称')
    return
  }
  const generation = sessionGeneration
  const tokenSnapshot = localStorage.getItem(TOKEN_KEY)
  actionLoading.value = 'create-app'
  try {
    const { data } = await portalApi.post('/v1/apps', appForm)
    if (!isCurrentSession(generation, tokenSnapshot)) return
    ElMessage.success('应用创建成功')
    showCreateAppPanel.value = false
    Object.assign(appForm, { appCode: '', name: '', department: '', description: '' })
    await loadAll()
    if (!isCurrentSession(generation, tokenSnapshot)) return
    if (data.data?.id) {
      const created = apps.value.find((a) => a.id === data.data.id)
      if (created) await selectApp(created)
    }
  } finally {
    if (generation === sessionGeneration) actionLoading.value = ''
  }
}

async function selectApp(app: ConsumerAppItem, preserveSecret = false) {
  const generation = sessionGeneration
  const tokenSnapshot = localStorage.getItem(TOKEN_KEY)
  const sequence = ++appRequestSequence
  appAbort?.abort()
  const controller = new AbortController()
  appAbort = controller

  selectedApp.value = app
  if (!preserveSecret) issuedCred.value = null
  try {
    const { data } = await portalApi.get(`/v1/apps/${app.id}/credentials`, { signal: controller.signal })
    if (sequence !== appRequestSequence || !isCurrentSession(generation, tokenSnapshot) || selectedApp.value?.id !== app.id) {
      return
    }
    credentials.value = data.data || []
  } catch (err) {
    if (!axios.isCancel(err)) {
      // handled by interceptor
    }
  }
}

async function issueCredential() {
  if (!selectedApp.value) return
  await ElMessageBox.confirm(
    '轮换顺序：先签发新密钥并更新调用方，验证新密钥可用后，再吊销旧密钥。AppSecret 仅展示一次。',
    '签发新密钥对',
    { confirmButtonText: '签发并立即保存 Secret', cancelButtonText: '取消' },
  )
  const appId = selectedApp.value.id
  const generation = sessionGeneration
  const tokenSnapshot = localStorage.getItem(TOKEN_KEY)
  const isStillActive = () => isCurrentSession(generation, tokenSnapshot) && selectedApp.value?.id === appId
  actionLoading.value = 'issue-credential'
  try {
    const { data } = await portalApi.post(`/v1/apps/${appId}/credentials`)
    if (!isStillActive()) return
    issuedCred.value = data.data
    ElMessage.success('新密钥对已签发，请立即复制保存 AppSecret')
    const credRes = await portalApi.get(`/v1/apps/${appId}/credentials`)
    if (!isStillActive()) return
    credentials.value = credRes.data.data || []
  } finally {
    if (generation === sessionGeneration) actionLoading.value = ''
  }
}

async function revokeCred(cred: AppCredentialItem) {
  if (!selectedApp.value) return
  await ElMessageBox.confirm(
    `吊销 ${cred.appKey} 后，该凭证及其已签发 JWT 将立即失效。请确认调用方已切换到新密钥。`,
    '吊销凭证',
    { type: 'warning', confirmButtonText: '确认吊销', cancelButtonText: '取消' },
  )
  const appId = selectedApp.value.id
  const generation = sessionGeneration
  const tokenSnapshot = localStorage.getItem(TOKEN_KEY)
  await portalApi.post(`/v1/credentials/${cred.id}/revoke`)
  if (!isCurrentSession(generation, tokenSnapshot)) return
  ElMessage.warning(`凭证 ${cred.appKey} 已吊销`)
  if (selectedApp.value?.id === appId) {
    const credRes = await portalApi.get(`/v1/apps/${appId}/credentials`)
    if (isCurrentSession(generation, tokenSnapshot) && selectedApp.value?.id === appId) {
      credentials.value = credRes.data.data || []
    }
  }
}

function handleUnauthorized(event: Event) {
  if ((event as CustomEvent<string>).detail === TOKEN_KEY) {
    loggedIn.value = false
    resetSessionState()
  }
}
onMounted(() => {
  window.addEventListener('data-api:unauthorized', handleUnauthorized)
  loadAll()
})
onBeforeUnmount(() => {
  abortInFlightRequests()
  window.removeEventListener('data-api:unauthorized', handleUnauthorized)
})
</script>

<template>
  <div class="developer-content">
        <!-- View 1A: API Marketplace Lobby (Left Category Sidebar + Search/Filter Bar + Card Grid) -->
        <div v-if="activeMenu === 'catalog' && !activeDetailItem" class="market-layout" :class="{ 'cat-collapsed': catSiderCollapsed }">
          <!-- Left Category Sidebar ("接口分类大全") -->
          <aside class="market-cat-sider" :class="{ collapsed: catSiderCollapsed }">
            <div class="cat-sider-header">
              <span v-if="!catSiderCollapsed" class="cat-header-title">接口分类大全</span>
              <button
                type="button"
                class="cat-collapse-btn"
                :title="catSiderCollapsed ? '展开分类栏' : '收起分类栏'"
                :aria-label="catSiderCollapsed ? '展开分类栏' : '收起分类栏'"
                :aria-expanded="!catSiderCollapsed"
                aria-controls="market-category-navigation"
                @click="toggleCatSider"
              >
                <el-icon><component :is="catSiderCollapsed ? DArrowRight : DArrowLeft" /></el-icon>
              </button>
            </div>
            <div id="market-category-navigation" class="cat-sider-scroll">
              <button
                type="button"
                class="cat-nav-item"
                :class="{ active: selectedCategory === '' && quickFilter === 'NONE' }"
                :title="`所有接口 (${totalCatalogCount})`"
                @click="selectMarketCategory('')"
              >
                <el-icon><Grid /></el-icon>
                <span class="cat-nav-name">所有接口</span>
                <span class="cat-nav-count">{{ totalCatalogCount }}</span>
              </button>
              <button
                v-for="cat in catalogCategories"
                :key="cat.name"
                type="button"
                class="cat-nav-item"
                :class="{ active: selectedCategory === cat.name && quickFilter === 'NONE' }"
                :title="catSiderCollapsed ? `${cat.name} (${cat.count})` : (cat.description || cat.name)"
                @click="selectMarketCategory(cat.name)"
              >
                <el-icon><component :is="categoryIcon(cat.name)" /></el-icon>
                <span class="cat-nav-name">{{ cat.name }}</span>
                <span class="cat-nav-count">{{ cat.count }}</span>
              </button>

              <div class="cat-divider" />
              <div class="cat-section-title" style="margin-top: 14px">快捷筛选</div>
              <button
                type="button"
                class="cat-nav-item"
                :class="{ active: quickFilter === 'OPEN_ONLY' }"
                title="自动审批接口"
                @click="selectQuickFilter('OPEN_ONLY')"
              >
                <el-icon><Compass /></el-icon>
                <span class="cat-nav-name">自动审批接口</span>
              </button>
              <button
                type="button"
                class="cat-nav-item"
                :class="{ active: quickFilter === 'SUBSCRIBED_ONLY' }"
                :title="`我已订阅接口 (${subscribedVersionIds.size})`"
                @click="selectQuickFilter('SUBSCRIBED_ONLY')"
              >
                <el-icon><Star /></el-icon>
                <span class="cat-nav-name">我已订阅接口</span>
                <span class="cat-nav-count">{{ subscribedVersionIds.size }}</span>
              </button>
            </div>
          </aside>

          <!-- Right Marketplace Search Bar + Responsive API Card Grid -->
          <section class="market-main">
            <el-card shadow="never" class="market-toolbar-card">
              <div class="market-toolbar">
                <div class="market-search-wrap">
                  <el-input
                    v-model="keyword"
                    size="large"
                    placeholder="搜索接口名称、路径、描述或分类..."
                    clearable
                    :prefix-icon="Search"
                    @keyup.enter="loadCatalog"
                    @clear="loadCatalog"
                  >
                    <template #append>
                      <el-button type="primary" class="search-btn" @click="loadCatalog">搜索</el-button>
                    </template>
                  </el-input>
                </div>

                <div class="market-filters">
                  <span class="filter-label">排序：</span>
                  <el-select v-model="sortBy" size="default" style="width: 118px">
                    <el-option value="LATEST" label="最新上线" />
                    <el-option value="POPULAR" label="订阅最多" />
                  </el-select>
                  <span class="filter-label">审批类型：</span>
                  <el-select v-model="accessFilter" size="default" style="width: 118px">
                    <el-option value="ALL" label="全部类型" />
                    <el-option value="OPEN" label="自动审批" />
                    <el-option value="RESTRICTED" label="人工审批" />
                  </el-select>
                </div>
              </div>
            </el-card>

            <div v-loading="catalogLoading" class="market-grid-wrap">
              <div v-if="displayedCatalog.length" class="market-card-grid">
                <article
                  v-for="item in displayedCatalog"
                  :key="item.apiVersionId"
                  class="api-market-card"
                  role="button"
                  tabindex="0"
                  @click="openCatalogDetail(item)"
                  @keydown.enter="openCatalogDetail(item)"
                >
                  <div class="card-head-row">
                    <span class="card-icon-badge" :style="{ background: `${categoryColor(item.category)}15`, color: categoryColor(item.category) }">
                      <el-icon :size="18"><component :is="categoryIcon(item.category)" /></el-icon>
                    </span>
                    <span class="access-pill" :class="item.accessLevel === 'OPEN' ? 'pill-open' : 'pill-restricted'">
                      {{ item.accessLevel === 'OPEN' ? '自动审批' : '人工审批' }}
                    </span>
                    <span v-if="subscribedVersionIds.has(item.apiVersionId)" class="access-pill pill-subscribed">
                      已订阅
                    </span>
                    <el-tag v-if="item.status === 'DEPRECATED'" size="small" type="warning" style="margin-left: auto">已废弃</el-tag>
                  </div>

                  <h3 class="market-card-title" :title="item.name">{{ item.name }}</h3>
                  <div class="market-card-id">
                    <span class="id-chip">ID {{ item.apiId }}</span>
                    <el-tag size="small" :type="item.httpMethod === 'GET' ? 'primary' : 'warning'" effect="plain">{{ item.httpMethod }}</el-tag>
                    <span class="ver-chip">{{ item.versionTag }}</span>
                  </div>

                  <p class="market-card-desc">
                    {{ item.description || item.fullPath }}
                  </p>

                  <div class="capability-row">
                    <span class="cap-badge" title="企业级严格只读数据服务">只读</span>
                    <span class="cap-badge" title="支持 OAuth2 JWT 与 HMAC-SHA256 双重鉴权">鉴权</span>
                    <span v-if="item.hasMasking" class="cap-badge cap-mask" title="字段级脱敏保护">脱敏</span>
                    <span class="cap-cat">{{ item.category || '未分类' }}</span>
                  </div>

                  <div class="market-card-footer">
                    <div class="footer-stats">
                      <span>订阅应用：<strong>{{ item.subscriberCount ?? 0 }}</strong> 个</span>
                      <span class="ws-text">空间：{{ item.workspaceCode }}</span>
                    </div>
                    <span class="detail-link">详情 →</span>
                  </div>
                </article>
              </div>
              <el-card v-else shadow="never">
                <el-empty
                  :description="selectedCategory ? `「${selectedCategory}」分类下暂无匹配的已发布接口` : '暂无匹配的已发布接口'"
                  :image-size="84"
                >
                  <el-button v-if="selectedCategory || keyword || accessFilter !== 'ALL' || quickFilter !== 'NONE'" type="primary" plain
                    @click="selectedCategory = ''; keyword = ''; accessFilter = 'ALL'; quickFilter = 'NONE'; loadCatalog()">
                    重置全部筛选条件
                  </el-button>
                </el-empty>
              </el-card>
            </div>
          </section>
        </div>

        <!-- View 1B: Full-Page API Detail & Inline Subscription Workbench (Zero Modals!) -->
        <div v-else-if="activeMenu === 'catalog' && activeDetailItem" class="detail-page">
          <el-card shadow="never" class="detail-topbar-card">
            <div class="api-hero">
              <div style="display: flex; align-items: center; gap: 12px; flex-wrap: wrap">
                <el-button :icon="ArrowLeft" @click="backToMarket">返回接口市场</el-button>
                <span class="card-icon-badge" :style="{ background: `${categoryColor(activeDetailItem.category)}15`, color: categoryColor(activeDetailItem.category) }">
                  <el-icon :size="18"><component :is="categoryIcon(activeDetailItem.category)" /></el-icon>
                </span>
                <div>
                  <div style="display: flex; align-items: center; gap: 8px; flex-wrap: wrap">
                    <h3 style="margin: 0; font-size: 17px">{{ activeDetailItem.name }} ({{ activeDetailItem.versionTag }})</h3>
                    <el-tag effect="plain">{{ activeDetailItem.category || '未分类' }}</el-tag>
                    <el-tag :type="activeDetailItem.accessLevel === 'OPEN' ? 'success' : 'info'">
                      {{ activeDetailItem.accessLevel === 'OPEN' ? '自动审批' : '人工审批' }}
                    </el-tag>
                    <el-tag v-if="activeDetailItem.status === 'DEPRECATED'" type="warning">已废弃 · 不接受新订阅</el-tag>
                    <el-tag v-if="selectedSubscription" type="success">{{ selectedSubscription.status === 'APPROVED' ? '已订阅' : '审批中' }}</el-tag>
                  </div>
                  <div style="display: flex; align-items: center; gap: 8px; margin-top: 6px; flex-wrap: wrap">
                    <el-tag size="small" :type="activeDetailItem.httpMethod === 'GET' ? 'primary' : 'warning'">{{ activeDetailItem.httpMethod }}</el-tag>
                    <code>{{ activeDetailItem.fullPath }}</code>
                    <el-button link type="primary" size="small" :icon="CopyDocument" @click="copyText(activeDetailItem.fullPath, '接口路径')">复制路径</el-button>
                  </div>
                </div>
              </div>
            </div>
          </el-card>

          <div class="detail-split">
            <!-- Left 63%: Complete OpenAPI Contract & Code Snippets -->
            <el-card shadow="never" v-loading="loadingDoc">
              <template #header>
                <div class="bar">
                  <span class="pane-title">接口契约与多语言调用示例</span>
                  <div v-if="currentDoc" style="display: flex; gap: 8px; align-items: center">
                    <el-radio-group v-model="snippetLang" size="small">
                      <el-radio-button value="curl">curl (Bearer JWT)</el-radio-button>
                      <el-radio-button value="python">Python (HMAC)</el-radio-button>
                      <el-radio-button value="java">Java (HMAC)</el-radio-button>
                    </el-radio-group>
                    <el-button size="small" plain :icon="CopyDocument" @click="copyText(currentDoc.codeSnippets[snippetLang], '调用代码')">
                      复制示例
                    </el-button>
                  </div>
                </div>
              </template>

              <div v-if="currentDoc">
                <pre class="code-box">{{ currentDoc.codeSnippets[snippetLang] }}</pre>
                <h4>请求参数</h4>
                <el-table :data="docParameters" size="small" border empty-text="无自定义参数">
                  <el-table-column prop="name" label="参数" min-width="130" />
                  <el-table-column prop="in" label="位置" width="80" />
                  <el-table-column prop="type" label="类型" width="100" />
                  <el-table-column label="必填" width="70"><template #default="{ row }">{{ row.required ? '是' : '否' }}</template></el-table-column>
                  <el-table-column prop="defaultValue" label="默认值" width="100" />
                  <el-table-column prop="description" label="说明" min-width="170" />
                </el-table>
                <h4>响应字段</h4>
                <el-table v-if="responseFields.length" :data="responseFields" size="small" border>
                  <el-table-column prop="name" label="字段" min-width="150" />
                  <el-table-column prop="type" label="类型" width="110" />
                  <el-table-column prop="description" label="说明" min-width="180" />
                </el-table>
                <el-alert v-else type="info" :closable="false" title="该版本尚未定义 responseSchema，请在 Console 草稿中补充后发布新版本。" />
                <h4>错误响应</h4>
                <el-table :data="docErrors" size="small" border>
                  <el-table-column prop="status" label="HTTP" width="90" />
                  <el-table-column prop="description" label="场景" min-width="260" />
                </el-table>
                <el-collapse style="margin-top: 16px">
                  <el-collapse-item title="查看 / 复制 OpenAPI 3.0.3 JSON" name="openapi">
                    <el-button size="small" :icon="CopyDocument" style="margin-bottom: 8px" @click="copyText(currentDoc.openApiJson, 'OpenAPI JSON')">复制 JSON</el-button>
                    <pre class="code-box">{{ currentDoc.openApiJson }}</pre>
                  </el-collapse-item>
                </el-collapse>
              </div>
            </el-card>

            <!-- Right 37%: Always-Visible Inline Subscription Card -->
            <el-card shadow="never" class="subscribe-card">
              <template #header>
                <span class="pane-title">申请版本订阅（{{ activeDetailItem.versionTag }}）</span>
              </template>

              <el-alert
                type="info"
                :closable="false"
                style="margin-bottom: 16px"
                :title="`订阅严格绑定至具体版本 ${activeDetailItem.versionTag}，后续发布新版本需单独申请授权。`"
              />

              <el-form :model="applyForm" label-position="top">
                <el-form-item label="选择调用方应用（Consumer App）">
                  <el-select v-model="applyForm.appId" placeholder="请选择应用" style="width: 100%">
                    <el-option v-for="a in apps" :key="a.id" :value="a.id" :label="`${a.name} (${a.appCode})`" />
                  </el-select>
                </el-form-item>

                <el-alert
                  v-if="selectedSubscription"
                  type="success"
                  :closable="false"
                  style="margin-bottom: 14px"
                  :title="selectedSubscription.status === 'APPROVED'
                    ? `当前应用已获批此版本（QPS: ${selectedSubscription.approvedQps ?? '不限'}，日配额: ${selectedSubscription.approvedDailyQuota ?? '不限'}）`
                    : '当前应用已有待审批申请，请等待工作空间管理员审批。'"
                />

                <div class="two-col">
                  <el-form-item label="期望 QPS（> 0）">
                    <el-input-number v-model="applyForm.requestedQps" :min="1" style="width: 100%" />
                  </el-form-item>
                  <el-form-item label="期望日配额（> 0）">
                    <el-input-number v-model="applyForm.requestedDailyQuota" :min="1" :step="1000" style="width: 100%" />
                  </el-form-item>
                </div>
                <el-form-item label="申请用途说明">
                  <el-input v-model="applyForm.applyReason" type="textarea" :rows="3" placeholder="说明调用场景、预期峰值与业务方" />
                </el-form-item>
                <el-button
                  type="primary"
                  size="large"
                  style="width: 100%"
                  :loading="actionLoading === 'apply'"
                  :disabled="activeDetailItem.status === 'DEPRECATED' || Boolean(selectedSubscription)"
                  @click="submitApply"
                >
                  {{ activeDetailItem.status === 'DEPRECATED' ? '该版本已废弃' : selectedSubscription ? '当前应用已订阅' : '提交版本订阅申请' }}
                </el-button>
              </el-form>
            </el-card>
          </div>
        </div>

        <!-- View 2: Split Consumer Apps & Credential Rotation Workbench -->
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
                  <el-button type="primary" size="small" :loading="actionLoading === 'create-app'" @click="createApp">立即创建</el-button>
                </div>
              </el-form>
            </div>

            <div class="item-list">
              <div
                v-for="app in apps"
                :key="app.id"
                class="list-card"
                role="button"
                tabindex="0"
                :class="{ active: selectedApp?.id === app.id }"
                @click="selectApp(app)"
                @keydown.enter="selectApp(app)"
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
                <el-button type="primary" :icon="Plus" :loading="actionLoading === 'issue-credential'" @click="issueCredential">签发新密钥对</el-button>
              </div>
            </template>

            <template v-if="selectedApp">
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
                <el-radio-button value="REJECTED">已拒绝</el-radio-button>
                <el-radio-button value="REVOKED">已吊销</el-radio-button>
              </el-radio-group>
            </div>
          </template>
          <el-table :data="filteredSubs" empty-text="暂无订阅记录">
            <el-table-column label="应用" min-width="150">
              <template #default="{ row }">{{ appLabel(row.appId) }}</template>
            </el-table-column>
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
            <el-table-column label="当日用量" min-width="150">
              <template #default="{ row }">{{ row.status === 'APPROVED' ? usageText(row.id, 'day') : '-' }}</template>
            </el-table-column>
            <el-table-column label="当月用量" min-width="150">
              <template #default="{ row }">{{ row.status === 'APPROVED' ? usageText(row.id, 'month') : '-' }}</template>
            </el-table-column>
            <el-table-column prop="approvalComment" label="审批备注" min-width="160" />
          </el-table>
        </el-card>
  </div>
</template>

<style scoped>
.developer-content { min-width: 0; }

/* --- Modern API Marketplace Lobby (Left Category Sider + Card Grid) --- */
.market-layout {
  display: grid;
  grid-template-columns: 224px minmax(0, 1fr);
  gap: 16px;
  align-items: start;
  transition: grid-template-columns 0.2s ease;
}
.market-layout.cat-collapsed {
  grid-template-columns: 56px minmax(0, 1fr);
}
.market-cat-sider {
  position: sticky;
  top: 0;
  max-height: calc(100vh - var(--app-header-height) - 32px);
  display: flex;
  flex-direction: column;
  background: #fff;
  border: 1px solid #edf0f5;
  border-radius: 10px;
  overflow: hidden;
}
.cat-sider-header {
  flex: none;
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 6px;
  padding: 12px 10px 10px 14px;
  border-bottom: 1px solid #f2f4f7;
}
.market-cat-sider.collapsed .cat-sider-header {
  justify-content: center;
  padding: 10px 6px;
}
.cat-header-title {
  font-size: 12px;
  font-weight: 600;
  color: var(--el-text-color-secondary);
  letter-spacing: 0.5px;
  white-space: nowrap;
}
.cat-collapse-btn {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  width: 28px;
  height: 28px;
  border: none;
  border-radius: 6px;
  background: transparent;
  color: var(--el-text-color-secondary);
  cursor: pointer;
  transition: background 0.15s, color 0.15s;
}
.cat-collapse-btn:hover {
  background: #f0f5ff;
  color: #1677ff;
}
.cat-sider-scroll {
  flex: 1;
  min-height: 0;
  overflow-y: auto;
  overscroll-behavior: contain;
  padding: 8px 10px 12px;
  scrollbar-width: thin;
  scrollbar-color: #d9dfe9 transparent;
}
.market-cat-sider.collapsed .cat-sider-scroll {
  padding: 8px 6px 12px;
}
.cat-sider-scroll::-webkit-scrollbar {
  width: 5px;
}
.cat-sider-scroll::-webkit-scrollbar-thumb {
  background: #d9dfe9;
  border-radius: 4px;
}
.cat-sider-scroll::-webkit-scrollbar-track {
  background: transparent;
}
.cat-divider {
  display: none;
  height: 1px;
  margin: 10px 6px;
  background: #edf0f5;
}
.market-cat-sider.collapsed .cat-divider {
  display: block;
}
.market-cat-sider.collapsed .cat-section-title,
.market-cat-sider.collapsed .cat-nav-name,
.market-cat-sider.collapsed .cat-nav-count {
  display: none;
}
.cat-section-title {
  padding: 4px 12px 8px;
  font-size: 12px;
  font-weight: 600;
  color: var(--el-text-color-secondary);
  letter-spacing: 0.5px;
}
.cat-nav-item {
  width: 100%;
  display: flex;
  align-items: center;
  gap: 10px;
  padding: 9px 12px;
  margin-bottom: 2px;
  border: none;
  border-radius: 8px;
  background: transparent;
  color: var(--el-text-color-regular);
  font-size: 14px;
  cursor: pointer;
  transition: all 0.15s;
  position: relative;
  text-align: left;
}
.market-cat-sider.collapsed .cat-nav-item {
  justify-content: center;
  padding: 10px 0;
  gap: 0;
}
.cat-nav-item:hover { background: #f5f8ff; color: #1677ff; }
.cat-nav-item.active {
  background: #e6f4ff;
  color: #1677ff;
  font-weight: 600;
}
.cat-nav-item.active::before {
  content: '';
  position: absolute;
  left: 0;
  top: 7px;
  bottom: 7px;
  width: 3px;
  border-radius: 0 3px 3px 0;
  background: #1677ff;
}
.cat-nav-name { flex: 1; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.cat-nav-count {
  font-size: 12px;
  color: var(--el-text-color-secondary);
  background: #f0f3f8;
  padding: 1px 7px;
  border-radius: 10px;
}
.cat-nav-item.active .cat-nav-count { background: #fff; color: #1677ff; }

.market-main { display: flex; flex-direction: column; gap: 14px; min-width: 0; }
.market-toolbar-card :deep(.el-card__body) { padding: 14px 16px; }
.market-toolbar { display: flex; justify-content: space-between; align-items: center; gap: 14px; flex-wrap: wrap; }
.market-search-wrap { flex: 1; min-width: 260px; max-width: 540px; }
.market-search-wrap :deep(.el-input-group__append) { background: #1677ff; border-color: #1677ff; color: #fff; }
.market-search-wrap :deep(.el-input-group__append .el-button) { color: #fff; font-weight: 500; }
.market-filters { display: flex; align-items: center; gap: 10px; flex-wrap: wrap; }
.filter-label { font-size: 13px; color: var(--el-text-color-secondary); }

.market-grid-wrap { min-height: 220px; }
.market-card-grid {
  display: grid;
  grid-template-columns: repeat(auto-fill, minmax(268px, 1fr));
  gap: 16px;
}
.api-market-card {
  display: flex;
  flex-direction: column;
  background: #fff;
  border: 1px solid #edf0f5;
  border-radius: 10px;
  padding: 18px 18px 14px;
  cursor: pointer;
  transition: transform 0.16s ease, box-shadow 0.16s ease, border-color 0.16s ease;
}
.api-market-card:hover {
  transform: translateY(-2px);
  border-color: #91caff;
  box-shadow: 0 8px 20px rgba(22, 119, 255, 0.08);
}
.card-head-row { display: flex; align-items: center; gap: 8px; margin-bottom: 12px; }
.card-icon-badge {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  width: 34px;
  height: 34px;
  border-radius: 9px;
  flex: none;
}
.access-pill {
  display: inline-flex;
  align-items: center;
  padding: 2px 9px;
  border-radius: 12px;
  font-size: 12px;
  font-weight: 500;
}
.pill-open { color: #08979c; background: #e6fffb; border: 1px solid #87e8de; }
.pill-restricted { color: #1677ff; background: #e6f4ff; border: 1px solid #91caff; }
.pill-subscribed { color: #389e0d; background: #f6ffed; border: 1px solid #b7eb8f; }

.market-card-title {
  margin: 0 0 6px;
  font-size: 16px;
  font-weight: 600;
  color: var(--el-text-color-primary);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.market-card-id {
  display: flex;
  align-items: center;
  gap: 6px;
  margin-bottom: 10px;
  font-size: 12px;
  color: var(--el-text-color-secondary);
}
.id-chip {
  padding: 1px 6px;
  background: #f5f7fa;
  border-radius: 4px;
  font-family: ui-monospace, SFMono-Regular, Menlo, monospace;
}
.ver-chip { font-weight: 500; color: var(--el-text-color-regular); }
.market-card-desc {
  margin: 0 0 12px;
  font-size: 13px;
  line-height: 1.55;
  color: var(--el-text-color-secondary);
  display: -webkit-box;
  -webkit-line-clamp: 2;
  -webkit-box-orient: vertical;
  overflow: hidden;
  min-height: 40px;
  word-break: break-all;
}
.capability-row { display: flex; align-items: center; gap: 6px; flex-wrap: wrap; margin-bottom: 14px; }
.cap-badge {
  font-size: 11px;
  padding: 2px 6px;
  border-radius: 4px;
  background: #f0f2f5;
  color: #595959;
}
.cap-mask { background: #fff7e6; color: #d46b08; }
.cap-cat {
  margin-left: auto;
  font-size: 12px;
  color: #1677ff;
  background: #f0f7ff;
  padding: 1px 8px;
  border-radius: 4px;
}
.market-card-footer {
  margin-top: auto;
  padding-top: 12px;
  border-top: 1px solid #f2f4f7;
  display: flex;
  justify-content: space-between;
  align-items: center;
  font-size: 12px;
  color: var(--el-text-color-secondary);
}
.footer-stats { display: flex; align-items: center; gap: 10px; }
.footer-stats strong { color: var(--el-text-color-primary); font-weight: 600; }
.ws-text { color: #8c8c8c; }
.detail-link { color: #1677ff; font-weight: 500; }

/* --- Full-Page Detail & Subscribe View --- */
.detail-page { display: flex; flex-direction: column; gap: 14px; }
.detail-split { display: grid; grid-template-columns: minmax(0, 1.65fr) 390px; gap: 16px; align-items: start; }
.subscribe-card { position: sticky; top: 0; }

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

@media (max-width: 900px) {
  .market-layout, .market-layout.cat-collapsed, .detail-split, .split-workbench {
    grid-template-columns: minmax(0, 1fr);
  }
  .market-cat-sider {
    position: static;
    max-height: none;
    overflow: visible;
  }
  .cat-sider-header, .cat-section-title, .cat-divider,
  .market-cat-sider.collapsed .cat-divider {
    display: none;
  }
  .cat-sider-scroll, .market-cat-sider.collapsed .cat-sider-scroll {
    display: flex;
    gap: 6px;
    overflow-x: auto;
    overflow-y: visible;
    padding: 10px;
    scrollbar-width: thin;
  }
  .cat-nav-item, .market-cat-sider.collapsed .cat-nav-item {
    flex: none;
    width: auto;
    margin: 0;
    padding: 8px 12px;
    gap: 8px;
    white-space: nowrap;
  }
  .market-cat-sider.collapsed .cat-nav-name,
  .market-cat-sider.collapsed .cat-nav-count {
    display: inline;
  }
  .cat-nav-item.active::before { display: none; }
  .cat-nav-name { flex: none; }
  .subscribe-card { position: static; }
  .item-list { max-height: none; }
}

@media (max-width: 600px) {
  .market-search-wrap { min-width: 0; width: 100%; }
  .market-toolbar { align-items: stretch; }
  .market-card-grid { grid-template-columns: minmax(0, 1fr); }
  .market-card-footer, .secret-row { align-items: flex-start; flex-wrap: wrap; }
  .two-col { grid-template-columns: minmax(0, 1fr); }
  .footer-stats { align-items: flex-start; flex-direction: column; gap: 4px; }
  .code-box { white-space: pre-wrap; word-break: break-word; }
}
</style>
