<script setup lang="ts">
import type { ApiCategoryItem, ApiVersionItem, DataApiItem, DatasourceItem, DryRunResult } from '@data-api/shared'
import { ArrowDown, ArrowLeft, ArrowUp, CaretRight, Close, Plus, Promotion, Search } from '@element-plus/icons-vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { computed, nextTick, reactive, ref, watch } from 'vue'
import { onBeforeRouteLeave, useRoute, useRouter } from 'vue-router'
import { consoleApi } from '@/api'
import { useSessionStore } from '@/stores/session'
import CategorySidebar from '@/components/CategorySidebar.vue'
import { usePersistentFlag } from '@/composables/usePersistentFlag'

interface ParamDef {
  name: string
  type: 'STRING' | 'INTEGER' | 'NUMBER' | 'BOOLEAN' | 'ARRAY'
  required: boolean
  defaultValue: string
  pattern?: string
}

interface MaskingDef {
  field: string
  strategy: 'MOBILE_PHONE' | 'ID_CARD' | 'EMAIL' | 'BANK_CARD' | 'CHINESE_NAME' | 'FIXED_PHONE' | 'ADDRESS' | 'REGEX' | 'FULL_MASK'
  regexPattern?: string
  regexReplacement?: string
}

const session = useSessionStore()
const route = useRoute()
const router = useRouter()
const apis = ref<DataApiItem[]>([])
const categories = ref<ApiCategoryItem[]>([])
const selectedCategory = ref('')
const newCategoryForm = reactive({ name: '', description: '' })
const savingCategory = ref(false)
const showCreateCategoryPanel = ref(false)
const reordering = ref(false)
const datasources = ref<DatasourceItem[]>([])
const versions = ref<ApiVersionItem[]>([])
const selectedApi = ref<DataApiItem | null>(null)
const selectedApiIds = ref<number[]>([])
const batchCategory = ref('')
const batchUpdating = ref(false)
const apiTableRef = ref()
const selectedVersionId = ref<number | 'new' | null>(null)
const keyword = ref('')
const showCreateApiPanel = ref(false)
const creatingApi = ref(false)
const savingVersion = ref(false)
const publishing = ref(false)
const runningDryRun = ref(false)
const dirty = ref(false)
const restoring = ref(false)

const dryRunParamsText = ref('{\n  "status": "PAID"\n}')
const dryRunViewMode = ref<'table' | 'json'>('table')
const dryRunResult = ref<DryRunResult | null>(null)

const apiForm = reactive({
  workspaceId: 1,
  code: '',
  name: '',
  description: '',
  category: '订单交易',
  httpMethod: 'GET' as 'GET' | 'POST',
  apiPath: '/orders/search',
  accessLevel: 'RESTRICTED' as 'OPEN' | 'RESTRICTED',
})

const verForm = reactive({
  datasourceId: undefined as number | undefined,
  versionTag: 'v1',
  queryMode: 'TEMPLATE' as 'WIZARD' | 'TEMPLATE',
  datasetName: 'demo_orders',
  queryTemplate:
    'SELECT id, order_no, customer_mobile, amount, status FROM demo_orders WHERE 1=1 <if test="status != null">AND status = #{status}</if> ORDER BY id ASC',
  selectFields: '*',
  sortableFields: 'id',
  defaultSortField: 'id',
  defaultSortDirection: 'DESC',
  params: [{ name: 'status', type: 'STRING', required: false, defaultValue: 'PAID', pattern: '' }] as ParamDef[],
  responseSchemaText: '{"type":"object","properties":{}}',
  maskingRules: [{ field: 'customer_mobile', strategy: 'MOBILE_PHONE' }] as MaskingDef[],
  enableCache: true,
  l1TtlSeconds: 30,
  l2TtlSeconds: 60,
  staleTtlSeconds: 300,
  cacheHitCountsQuota: true,
  staleCacheCountsQuota: false,
  maxPageSize: 1000,
  maxOffset: 10000,
  queryTimeoutMs: 10000,
  enableCursor: false,
})

const categoryOptions = computed(() => {
  const names = new Set<string>(categories.value.map((c) => c.name))
  for (const a of apis.value) {
    if (a.category) names.add(a.category)
  }
  names.add('未分类')
  return Array.from(names)
})

const categoryCounts = computed(() => {
  const counts: Record<string, number> = {}
  for (const a of apis.value) {
    const cat = a.category || '未分类'
    counts[cat] = (counts[cat] || 0) + 1
  }
  return counts
})

const { value: catSiderCollapsed, toggle: toggleCatSider } = usePersistentFlag('data-api-market-cat-collapsed')
const categoryNavItems = computed(() => categoryOptions.value.map((name) => {
  const configured = categories.value.find((category) => category.name === name)
  return {
    id: configured?.id,
    name,
    description: configured?.description,
    count: categoryCounts.value[name] || 0,
    sortOrder: configured?.sortOrder,
  }
}))

const filteredApis = computed(() => {
  const kw = keyword.value.trim().toLowerCase()
  return apis.value.filter((a) => {
    const apiCat = a.category || '未分类'
    if (selectedCategory.value && apiCat !== selectedCategory.value) return false
    if (!kw) return true
    return (
      a.name.toLowerCase().includes(kw) ||
      a.code.toLowerCase().includes(kw) ||
      a.apiPath.toLowerCase().includes(kw) ||
      apiCat.toLowerCase().includes(kw)
    )
  })
})

const currentVersion = computed(() =>
  typeof selectedVersionId.value === 'number'
    ? versions.value.find((v) => v.id === selectedVersionId.value) || null
    : null,
)

const isNewVersionMode = computed(() => selectedVersionId.value === 'new')
const versionEditable = computed(() => isNewVersionMode.value || currentVersion.value?.status === 'DRAFT')
const statusLabels: Record<string, string> = {
  DRAFT: '草稿', PUBLISHED: '已发布', DEPRECATED: '已废弃', OFFLINE: '已下线',
}

const dryRunColumns = computed(() => {
  if (!dryRunResult.value?.rows?.length) return []
  return Object.keys(dryRunResult.value.rows[0])
})

function parseJsonSafe<T>(raw: string | undefined, fallback: T): T {
  if (!raw) return fallback
  try {
    return JSON.parse(raw) as T
  } catch {
    return fallback
  }
}

async function loadApis() {
  if (!session.currentWorkspaceId) {
    apis.value = []
    datasources.value = []
    return
  }
  apiForm.workspaceId = session.currentWorkspaceId
  const [apiRes, dsRes, catRes] = await Promise.all([
    consoleApi.get(`/v1/workspaces/${session.currentWorkspaceId}/apis`),
    consoleApi.get(`/v1/workspaces/${session.currentWorkspaceId}/datasources`),
    consoleApi.get('/v1/api-categories'),
  ])
  apis.value = apiRes.data.data || []
  datasources.value = dsRes.data.data || []
  categories.value = catRes.data.data || []
  if (categories.value.length > 0 && !apiForm.category) {
    apiForm.category = categories.value[0].name
  }
  if (!verForm.datasourceId && datasources.value.length > 0) {
    verForm.datasourceId = datasources.value[0].id
  }
}

async function addCategory() {
  if (!newCategoryForm.name.trim()) {
    ElMessage.warning('请输入分类名称')
    return
  }
  savingCategory.value = true
  try {
    await consoleApi.post('/v1/api-categories', {
      name: newCategoryForm.name.trim(),
      description: newCategoryForm.description.trim() || undefined,
    })
    ElMessage.success(`分类「${newCategoryForm.name.trim()}」已创建`)
    newCategoryForm.name = ''
    newCategoryForm.description = ''
    showCreateCategoryPanel.value = false
    await loadApis()
  } finally {
    savingCategory.value = false
  }
}

function cancelCreateCategory() {
  showCreateCategoryPanel.value = false
  newCategoryForm.name = ''
  newCategoryForm.description = ''
}

async function deleteCategory(cat: ApiCategoryItem) {
  await ElMessageBox.confirm(`删除分类「${cat.name}」后，该分类下的接口将自动归入「未分类」，确定删除吗？`, '删除接口分类', {
    type: 'warning',
    confirmButtonText: '确认删除',
    cancelButtonText: '取消',
  })
  await consoleApi.delete(`/v1/api-categories/${cat.id}`)
  ElMessage.success(`已删除分类「${cat.name}」`)
  if (selectedCategory.value === cat.name) selectedCategory.value = ''
  await loadApis()
}

async function moveCategory(categoryId: number | undefined, direction: -1 | 1) {
  if (!categoryId) return
  const index = categories.value.findIndex((category) => category.id === categoryId)
  const target = index + direction
  if (index < 0 || target < 0 || target >= categories.value.length) return
  reordering.value = true
  try {
    const ordered = [...categories.value]
    const current = ordered[index]
    ordered[index] = ordered[target]
    ordered[target] = current
    await consoleApi.put('/v1/api-categories/order', { orderedIds: ordered.map((category) => category.id) })
    await loadApis()
  } finally {
    reordering.value = false
  }
}

async function updateSelectedApiCategory(newCat: string) {
  if (!selectedApi.value) return
  const { data } = await consoleApi.put(`/v1/apis/${selectedApi.value.id}`, { category: newCat })
  selectedApi.value = data.data
  ElMessage.success(`已更新接口分类为「${selectedApi.value?.category || '未分类'}」`)
  await loadApis()
}

function clearBatchSelection() {
  selectedApiIds.value = []
  apiTableRef.value?.clearSelection()
}

async function batchUpdateCategory() {
  if (!selectedApiIds.value.length || !batchCategory.value.trim()) return
  batchUpdating.value = true
  try {
    const { data } = await consoleApi.put('/v1/apis/batch-category', {
      workspaceId: session.currentWorkspaceId,
      apiIds: selectedApiIds.value,
      category: batchCategory.value.trim(),
    })
    ElMessage.success(`已将 ${data.data?.length || selectedApiIds.value.length} 个 API 归类到「${batchCategory.value.trim()}」`)
    batchCategory.value = ''
    clearBatchSelection()
    await loadApis()
  } finally {
    batchUpdating.value = false
  }
}

watch(filteredApis, clearBatchSelection)

async function createApi() {
  if (!apiForm.code.trim() || !apiForm.name.trim() || !apiForm.apiPath.trim()) {
    ElMessage.warning('请填写 API 编码、名称和路由路径')
    return
  }
  creatingApi.value = true
  try {
    const { data } = await consoleApi.post('/v1/apis', apiForm)
    ElMessage.success('Data API 创建成功，已进入版本设计与调试工作台')
    showCreateApiPanel.value = false
    apiForm.code = ''
    apiForm.name = ''
    apiForm.description = ''
    await loadApis()
    if (data.data) {
      await openWorkbench(data.data)
    }
  } finally {
    creatingApi.value = false
  }
}

async function openWorkbench(api: DataApiItem, updateRoute = true) {
  selectedApi.value = api
  dirty.value = false
  dryRunResult.value = null
  if (updateRoute && Number(route.query.api) !== api.id) {
    await router.push({ query: { ...route.query, api: String(api.id) } })
  }
  const { data } = await consoleApi.get(`/v1/apis/${api.id}/versions`)
  versions.value = data.data || []
  if (versions.value.length > 0) {
    selectVersion(versions.value[0])
  } else {
    startNewDraftVersion()
  }
}

async function backToList() {
  if (!(await confirmDiscard())) return
  selectedApi.value = null
  selectedVersionId.value = null
  dryRunResult.value = null
  dirty.value = false
  await router.push({ query: {} })
}

async function confirmDiscard() {
  if (!dirty.value) return true
  try {
    await ElMessageBox.confirm('当前版本修改尚未保存，确定放弃吗？', '未保存的修改', {
      type: 'warning', confirmButtonText: '放弃修改', cancelButtonText: '继续编辑',
    })
    return true
  } catch {
    return false
  }
}

async function requestSelectVersion(version: ApiVersionItem) {
  if (selectedVersionId.value === version.id || !(await confirmDiscard())) return
  selectVersion(version)
}

async function requestNewVersion() {
  if (!(await confirmDiscard())) return
  startNewDraftVersion()
}

function selectVersion(ver: ApiVersionItem) {
  restoring.value = true
  dirty.value = false
  dryRunResult.value = null
  selectedVersionId.value = ver.id
  verForm.datasourceId = ver.datasourceId
  verForm.versionTag = ver.versionTag
  verForm.queryMode = ver.queryMode
  verForm.datasetName = ver.datasetName || ''
  verForm.queryTemplate = ver.queryTemplate || ''
  const parsedParams = parseJsonSafe<Array<{ name: string; type?: string; required?: boolean; defaultValue?: unknown; pattern?: string }>>(
    ver.paramSchema,
    [],
  )
  verForm.params = parsedParams.map((p) => ({
    name: p.name,
    type: (p.type as ParamDef['type']) || 'STRING',
    required: Boolean(p.required),
    defaultValue: p.defaultValue !== undefined && p.defaultValue !== null ? String(p.defaultValue) : '',
    pattern: p.pattern || '',
  }))
  verForm.responseSchemaText = ver.responseSchema || '{"type":"object","properties":{}}'
  verForm.maskingRules = parseJsonSafe<MaskingDef[]>(ver.maskingRules, [])
  const cacheCfg = parseJsonSafe<{
    enabled?: boolean; l1TtlSeconds?: number; l2TtlSeconds?: number; staleTtlSeconds?: number
    cacheHitCountsQuota?: boolean; staleCacheCountsQuota?: boolean
  }>(ver.cacheConfig, { enabled: true })
  verForm.enableCache = Boolean(cacheCfg.enabled)
  verForm.l1TtlSeconds = cacheCfg.l1TtlSeconds || 30
  verForm.l2TtlSeconds = cacheCfg.l2TtlSeconds || 60
  verForm.staleTtlSeconds = cacheCfg.staleTtlSeconds || 300
  verForm.cacheHitCountsQuota = cacheCfg.cacheHitCountsQuota !== false
  verForm.staleCacheCountsQuota = cacheCfg.staleCacheCountsQuota === true
  const guardrail = parseJsonSafe<{
    maxPageSize?: number; maxOffset?: number; queryTimeoutMs?: number; enableCursor?: boolean
  }>(ver.guardrailConfig, {})
  verForm.maxPageSize = guardrail.maxPageSize || 1000
  verForm.maxOffset = guardrail.maxOffset || 10000
  verForm.queryTimeoutMs = guardrail.queryTimeoutMs || 10000
  verForm.enableCursor = guardrail.enableCursor === true
  const wizard = parseJsonSafe<{
    selectFields?: string[]; sortableFields?: string[]; defaultSortField?: string; defaultSortDirection?: string
  }>(ver.wizardConfig, {})
  verForm.selectFields = (wizard.selectFields || ['*']).join(',')
  verForm.sortableFields = (wizard.sortableFields || []).join(',')
  verForm.defaultSortField = wizard.defaultSortField || ''
  verForm.defaultSortDirection = wizard.defaultSortDirection || 'DESC'
  syncDryRunTemplateParams()
  nextTick(() => { restoring.value = false })
}

function startNewDraftVersion() {
  restoring.value = true
  dirty.value = false
  dryRunResult.value = null
  selectedVersionId.value = 'new'
  let nextNum = versions.value.length + 1
  while (versions.value.some((version) => version.versionTag === `v${nextNum}`)) nextNum += 1
  verForm.versionTag = `v${nextNum}`
  if (!verForm.datasourceId && datasources.value.length > 0) {
    verForm.datasourceId = datasources.value[0].id
  }
  syncDryRunTemplateParams()
  nextTick(() => { restoring.value = false })
}

function syncDryRunTemplateParams() {
  const sample: Record<string, unknown> = {}
  for (const p of verForm.params) {
    if (!p.name.trim()) continue
    if (p.defaultValue !== '') {
      if (p.type === 'INTEGER' || p.type === 'NUMBER') sample[p.name] = Number(p.defaultValue)
      else if (p.type === 'BOOLEAN') sample[p.name] = p.defaultValue === 'true'
      else if (p.type === 'ARRAY') sample[p.name] = p.defaultValue.split(',').map((item) => item.trim()).filter(Boolean)
      else sample[p.name] = p.defaultValue
    } else if (p.type === 'INTEGER' || p.type === 'NUMBER') {
      sample[p.name] = 1
    } else if (p.type === 'BOOLEAN') {
      sample[p.name] = true
    } else {
      sample[p.name] = ''
    }
  }
  dryRunParamsText.value = JSON.stringify(sample, null, 2)
}

function addParamRow() {
  verForm.params.push({ name: '', type: 'STRING', required: false, defaultValue: '', pattern: '' })
}

function removeParamRow(idx: number) {
  verForm.params.splice(idx, 1)
}

function addMaskingRow() {
  verForm.maskingRules.push({ field: '', strategy: 'MOBILE_PHONE' })
}

function removeMaskingRow(idx: number) {
  verForm.maskingRules.splice(idx, 1)
}

async function createVersion() {
  if (!selectedApi.value || !verForm.datasourceId) {
    ElMessage.warning('请先选择绑定的数据源')
    return
  }
  if (!verForm.versionTag.trim() || !verForm.datasetName.trim()) {
    ElMessage.warning('请填写版本号和主 Dataset')
    return
  }
  if (verForm.queryMode === 'TEMPLATE' && !verForm.queryTemplate.trim()) {
    ElMessage.warning('Template 模式必须填写 SQL 或 ES Query DSL')
    return
  }
  try {
    JSON.parse(verForm.responseSchemaText)
  } catch {
    ElMessage.warning('响应 Schema 必须是合法 JSON')
    return
  }
  savingVersion.value = true
  try {
    const cleanParams = verForm.params.filter((p) => p.name.trim()).map((p) => ({
      name: p.name.trim(), type: p.type, required: p.required,
      ...(p.pattern ? { pattern: p.pattern } : {}),
      ...(p.defaultValue !== '' ? {
        defaultValue: p.type === 'ARRAY' ? p.defaultValue.split(',').map((item) => item.trim()).filter(Boolean) : p.defaultValue,
      } : {}),
    }))
    const cleanMasking = verForm.maskingRules.filter((m) => m.field.trim())
    const payload = {
      datasourceId: verForm.datasourceId,
      versionTag: verForm.versionTag,
      queryMode: verForm.queryMode,
      datasetName: verForm.datasetName,
      queryTemplate: verForm.queryTemplate,
      wizardConfig: JSON.stringify({
        datasetName: verForm.datasetName,
        selectFields: verForm.selectFields.split(',').map((item) => item.trim()).filter(Boolean),
        filters: [],
        sortableFields: verForm.sortableFields.split(',').map((item) => item.trim()).filter(Boolean),
        defaultSortField: verForm.defaultSortField,
        defaultSortDirection: verForm.defaultSortDirection,
      }),
      paramSchema: JSON.stringify(cleanParams),
      responseSchema: verForm.responseSchemaText,
      guardrailConfig: JSON.stringify({
        maxPageSize: verForm.maxPageSize, maxOffset: verForm.maxOffset,
        queryTimeoutMs: verForm.queryTimeoutMs, enableCursor: verForm.enableCursor,
      }),
      cacheConfig: JSON.stringify({
        enabled: verForm.enableCache, l1Enabled: verForm.enableCache,
        l1TtlSeconds: verForm.l1TtlSeconds, l2TtlSeconds: verForm.l2TtlSeconds,
        staleTtlSeconds: verForm.staleTtlSeconds,
        cacheHitCountsQuota: verForm.cacheHitCountsQuota,
        staleCacheCountsQuota: verForm.staleCacheCountsQuota,
      }),
      maskingRules: JSON.stringify(cleanMasking),
    }
    const { data } = isNewVersionMode.value
      ? await consoleApi.post(`/v1/apis/${selectedApi.value.id}/versions`, payload)
      : await consoleApi.put(`/v1/api-versions/${currentVersion.value?.id}`, payload)
    ElMessage.success(`草稿版本 ${verForm.versionTag} 已保存，可继续编辑或运行脱敏试跑`)
    dirty.value = false
    const api = selectedApi.value
    if (api) await openWorkbench(api, false)
    if (data.data?.id) {
      const saved = versions.value.find((v) => v.id === data.data.id)
      if (saved) selectVersion(saved)
    }
  } finally {
    savingVersion.value = false
  }
}

async function publishCurrentVersion() {
  if (!currentVersion.value || !selectedApi.value) return
  await ElMessageBox.confirm(
    `发布后 ${currentVersion.value.versionTag} 的执行契约将永久冻结。确定发布吗？`,
    '发布 API Version',
    { type: 'warning', confirmButtonText: '确认发布', cancelButtonText: '取消' },
  )
  publishing.value = true
  try {
    await consoleApi.post(`/v1/api-versions/${currentVersion.value.id}/publish`)
    ElMessage.success(`版本 ${currentVersion.value.versionTag} 已发布并热广播至数据面`)
    await openWorkbench(selectedApi.value)
  } finally {
    publishing.value = false
  }
}

async function changeVersionStatus(target: 'PUBLISHED' | 'DEPRECATED' | 'OFFLINE') {
  if (!currentVersion.value || !selectedApi.value) return
  const consequences = {
    PUBLISHED: '重新启用后，已审批的版本订阅可以继续调用。',
    DEPRECATED: '废弃后现有订阅仍可调用，但 Portal 不再接受新订阅。',
    OFFLINE: '下线后所有调用立即返回 404，确定继续吗？',
  }
  await ElMessageBox.confirm(consequences[target], `${statusLabels[target]}版本`, { type: 'warning' })
  await consoleApi.post(`/v1/api-versions/${currentVersion.value.id}/status/${target}`)
  ElMessage.success(`版本已${statusLabels[target]}`)
  await openWorkbench(selectedApi.value, false)
}

async function clearCache() {
  if (!currentVersion.value || !selectedApi.value) return
  await ElMessageBox.confirm('将递增 Cache Epoch，L1/L2/Stale Cache 都会立即失效。', '清空版本缓存', { type: 'warning' })
  await consoleApi.post(`/v1/api-versions/${currentVersion.value.id}/clear-cache`)
  ElMessage.success('版本缓存已失效')
  await openWorkbench(selectedApi.value, false)
}

async function runDryRun() {
  if (dirty.value) {
    ElMessage.warning('请先保存草稿，再试跑最新配置')
    return
  }
  if (!currentVersion.value) {
    ElMessage.warning('请先保存为草稿版本后再执行脱敏试跑')
    return
  }
  let parsedParams: Record<string, unknown> = {}
  try {
    parsedParams = dryRunParamsText.value.trim() ? JSON.parse(dryRunParamsText.value) : {}
  } catch {
    ElMessage.error('调试参数不是合法 JSON')
    return
  }
  runningDryRun.value = true
  dryRunResult.value = null
  try {
    const { data } = await consoleApi.post(`/v1/api-versions/${currentVersion.value.id}/dry-run`, parsedParams)
    dryRunResult.value = data.data
  } finally {
    runningDryRun.value = false
  }
}

watch(() => session.currentWorkspaceId, async () => {
  selectedApi.value = null
  selectedVersionId.value = null
  dirty.value = false
  await loadApis()
  const routeApi = apis.value.find((api) => api.id === Number(route.query.api))
  if (routeApi) await openWorkbench(routeApi, false)
}, { immediate: true })
watch(() => route.query.api, async (id) => {
  if (!id && selectedApi.value) {
    selectedApi.value = null
    selectedVersionId.value = null
    dirty.value = false
  } else if (id && Number(id) !== selectedApi.value?.id) {
    const api = apis.value.find((item) => item.id === Number(id))
    if (api) await openWorkbench(api, false)
  }
})
watch(verForm, () => {
  if (!restoring.value) dirty.value = true
}, { deep: true })
onBeforeRouteLeave(() => confirmDiscard())
</script>

<template>
  <!-- Mode 1: API Directory + Inline Collapsible Quick-Create Panel -->
  <div v-if="!selectedApi">
    <el-card shadow="never">
      <template #header>
        <div class="card-bar">
          <div>
            <span class="title-lg">Data API 列表</span>
            <span class="sub-hint">点击任意行进入全页版本设计与实时脱敏调试工作台</span>
          </div>
          <div class="card-actions">
            <el-input v-model="keyword" class="list-search" placeholder="搜索名称 / 编码 / 路径" clearable :prefix-icon="Search" />
            <el-button type="primary" :icon="Plus" :disabled="!session.canDevelopCurrentWorkspace" @click="showCreateApiPanel = !showCreateApiPanel">
              {{ showCreateApiPanel ? '收起新建表单' : '新建 Data API' }}
            </el-button>
          </div>
        </div>
      </template>

      <div class="api-category-layout" :class="{ 'cat-collapsed': catSiderCollapsed }">
        <CategorySidebar
          :categories="categoryNavItems"
          :total-count="apis.length"
          :selected="selectedCategory"
          :collapsed="catSiderCollapsed"
          collapse-key="data-api-market-cat-collapsed"
          quick-title="分类管理"
          @select="(category) => { selectedCategory = category }"
          @toggle-collapse="toggleCatSider"
        >
          <template v-if="session.canDevelopCurrentWorkspace" #quick-filters>
            <div class="category-management">
              <el-button v-if="!showCreateCategoryPanel" plain :icon="Plus" @click="showCreateCategoryPanel = true">
                新增分类
              </el-button>
              <div v-else class="cat-inline-add">
                <el-input v-model="newCategoryForm.name" placeholder="新分类名称" @keyup.enter="addCategory" />
                <el-input v-model="newCategoryForm.description" placeholder="分类简介（可选）" @keyup.enter="addCategory" />
                <div class="cat-inline-add-actions">
                  <el-button type="primary" :loading="savingCategory" @click="addCategory">确认新增</el-button>
                  <el-button link :disabled="savingCategory" @click="cancelCreateCategory">取消</el-button>
                </div>
              </div>
            </div>
          </template>
          <template #category-actions="{ category }">
            <el-button
              link
              size="small"
              title="上移分类"
              aria-label="上移分类"
              :disabled="reordering || categories[0]?.id === category.id"
              @click.stop="moveCategory(category.id, -1)"
            >
              <el-icon><ArrowUp /></el-icon>
            </el-button>
            <el-button
              link
              size="small"
              title="下移分类"
              aria-label="下移分类"
              :disabled="reordering || categories[categories.length - 1]?.id === category.id"
              @click.stop="moveCategory(category.id, 1)"
            >
              <el-icon><ArrowDown /></el-icon>
            </el-button>
            <el-button
              v-if="session.isSuperAdmin"
              link
              type="danger"
              size="small"
              title="删除分类"
              aria-label="删除分类"
              @click.stop="deleteCategory(categories.find((item) => item.id === category.id)!)"
            >
              <el-icon><Close /></el-icon>
            </el-button>
          </template>
        </CategorySidebar>
        <div class="api-category-main">
      <div v-if="showCreateApiPanel" class="inline-create-box">
        <div class="inline-create-title">快速注册 Data API（创建后直接进入 SQL/DSL 与脱敏试跑工作台）</div>
        <el-form :model="apiForm" label-position="top">
          <div class="create-grid">
            <el-form-item label="编码"><el-input v-model="apiForm.code" placeholder="如 order_search" /></el-form-item>
            <el-form-item label="名称"><el-input v-model="apiForm.name" placeholder="如 订单分页查询" /></el-form-item>
            <el-form-item label="接口分类（支持自建）">
              <el-select
                v-model="apiForm.category"
                filterable
                allow-create
                default-first-option
                placeholder="选择或输入新分类"
                style="width: 100%"
              >
                <el-option v-for="cat in categoryOptions" :key="cat" :value="cat" :label="cat" />
              </el-select>
            </el-form-item>
            <el-form-item label="HTTP 方法">
              <el-radio-group v-model="apiForm.httpMethod">
                <el-radio-button value="GET">GET</el-radio-button>
                <el-radio-button value="POST">POST</el-radio-button>
              </el-radio-group>
            </el-form-item>
            <el-form-item label="路由路径"><el-input v-model="apiForm.apiPath" placeholder="/orders/search" /></el-form-item>
            <el-form-item label="授权模式">
              <el-select v-model="apiForm.accessLevel" style="width: 100%">
                <el-option value="RESTRICTED" label="RESTRICTED（人工审批）" />
                <el-option value="OPEN" label="OPEN（自动审批）" />
              </el-select>
            </el-form-item>
            <el-form-item label="说明" class="full-width"><el-input v-model="apiForm.description" placeholder="可选，接口用途说明" /></el-form-item>
          </div>
          <div style="display: flex; justify-content: flex-end; gap: 8px">
            <el-button @click="showCreateApiPanel = false">取消</el-button>
            <el-button type="primary" :loading="creatingApi" @click="createApi">创建并进入设计工作台</el-button>
          </div>
        </el-form>
      </div>

      <div v-if="selectedApiIds.length" class="batch-category-bar">
        <span>已选 <strong>{{ selectedApiIds.length }}</strong> 个 API</span>
        <el-select
          v-model="batchCategory"
          filterable
          allow-create
          default-first-option
          placeholder="批量归类到分类"
          style="width: 220px"
        >
          <el-option v-for="cat in categoryOptions" :key="cat" :value="cat" :label="cat" />
        </el-select>
        <el-button type="primary" :loading="batchUpdating" :disabled="!batchCategory.trim()" @click="batchUpdateCategory">
          批量归类
        </el-button>
        <el-button link :disabled="batchUpdating" @click="clearBatchSelection">取消选择</el-button>
      </div>
      <el-table ref="apiTableRef" :data="filteredApis" class="clickable" @row-click="openWorkbench" empty-text="暂无 Data API"
        @selection-change="(rows: DataApiItem[]) => { selectedApiIds = rows.map((row) => row.id) }">
        <el-table-column v-if="session.canDevelopCurrentWorkspace" type="selection" width="44" />
        <el-table-column prop="code" label="编码" width="160" />
        <el-table-column prop="name" label="名称" min-width="170" />
        <el-table-column prop="category" label="分类" width="120">
          <template #default="{ row }">
            <el-tag size="small" effect="plain">{{ row.category || '未分类' }}</el-tag>
          </template>
        </el-table-column>
        <el-table-column prop="httpMethod" label="方法" width="90">
          <template #default="{ row }">
            <el-tag :type="row.httpMethod === 'GET' ? 'primary' : 'warning'">{{ row.httpMethod }}</el-tag>
          </template>
        </el-table-column>
        <el-table-column prop="apiPath" label="调用路径" min-width="220">
          <template #default="{ row }"><code>{{ row.apiPath }}</code></template>
        </el-table-column>
        <el-table-column prop="accessLevel" label="授权策略" width="120" />
        <el-table-column prop="driftStatus" label="Schema 状态" width="140">
          <template #default="{ row }">
            <el-tag :type="row.driftStatus === 'NORMAL' ? 'success' : 'danger'">{{ row.driftStatus }}</el-tag>
          </template>
        </el-table-column>
        <el-table-column label="操作" width="140">
          <template #default="{ row }">
            <el-button link type="primary" @click.stop="openWorkbench(row)">进入工作台</el-button>
          </template>
        </el-table-column>
      </el-table>
        </div>
      </div>
    </el-card>
  </div>

  <!-- Mode 2: Full-Page Split API Design & Live Dry-Run Workbench -->
  <div v-else class="workbench-page">
    <el-card shadow="never" class="wb-topbar">
      <div class="card-bar">
        <div style="display: flex; align-items: center; gap: 12px; flex-wrap: wrap">
          <el-button :icon="ArrowLeft" @click="backToList">返回列表</el-button>
          <span class="title-lg">{{ selectedApi.name }}</span>
          <el-tag :type="selectedApi.httpMethod === 'GET' ? 'primary' : 'warning'">{{ selectedApi.httpMethod }}</el-tag>
          <code>{{ selectedApi.apiPath }}</code>
          <el-select
            :model-value="selectedApi.category || '未分类'"
            size="small"
            filterable
            allow-create
            default-first-option
            :disabled="!session.canDevelopCurrentWorkspace"
            style="width: 136px"
            placeholder="接口分类"
            @change="updateSelectedApiCategory"
          >
            <el-option v-for="cat in categoryOptions" :key="cat" :value="cat" :label="cat" />
          </el-select>
          <el-divider direction="vertical" />
          <div class="version-pills">
            <el-button
              v-for="v in versions"
              :key="v.id"
              size="small"
              :type="selectedVersionId === v.id ? 'primary' : 'default'"
              @click="requestSelectVersion(v)"
            >
              {{ v.versionTag }} · {{ statusLabels[v.status] || v.status }}
            </el-button>
            <el-button
              size="small"
              :type="isNewVersionMode ? 'primary' : 'default'"
              plain
              :icon="Plus"
              @click="requestNewVersion"
            >
              新建草稿版本
            </el-button>
          </div>
        </div>

        <div class="card-actions">
          <el-button v-if="versionEditable && session.canDevelopCurrentWorkspace" type="primary" :loading="savingVersion" @click="createVersion">
            保存草稿版本
          </el-button>
          <el-button v-if="currentVersion && currentVersion.status !== 'DRAFT'" @click="clearCache">清缓存</el-button>
          <el-button v-if="currentVersion?.status === 'PUBLISHED'" @click="changeVersionStatus('DEPRECATED')">废弃</el-button>
          <el-button v-if="currentVersion && ['PUBLISHED', 'DEPRECATED'].includes(currentVersion.status)"
            type="danger" plain @click="changeVersionStatus('OFFLINE')">下线</el-button>
          <el-button v-if="currentVersion && ['DEPRECATED', 'OFFLINE'].includes(currentVersion.status)"
            type="success" plain @click="changeVersionStatus('PUBLISHED')">重新启用</el-button>
          <el-button
            v-if="currentVersion && currentVersion.status === 'DRAFT' && session.canDevelopCurrentWorkspace"
            type="success"
            :icon="Promotion"
            :loading="publishing"
            @click="publishCurrentVersion"
          >
            发布 {{ currentVersion.versionTag }}
          </el-button>
        </div>
      </div>
    </el-card>

    <div class="wb-split">
      <!-- Left 58%: Spacious Version Designer -->
      <el-card shadow="never" class="wb-left">
        <template #header>
          <div class="card-bar">
            <span class="title-md">
              {{ isNewVersionMode ? `新建草稿版本（${verForm.versionTag}）` : `版本契约详情 · ${currentVersion?.versionTag}` }}
            </span>
            <el-tag v-if="currentVersion" :type="currentVersion.status === 'PUBLISHED' ? 'success' : 'info'">
              {{ statusLabels[currentVersion.status] || currentVersion.status }}
              {{ currentVersion.status === 'DRAFT' ? '（可编辑）' : '（契约只读，变更请新建版本）' }}
            </el-tag>
          </div>
        </template>

        <el-form :model="verForm" label-position="top" :disabled="!versionEditable || !session.canDevelopCurrentWorkspace">
          <div class="meta-grid">
            <el-form-item label="查询模式">
              <el-radio-group v-model="verForm.queryMode">
                <el-radio-button value="TEMPLATE">Template</el-radio-button>
                <el-radio-button value="WIZARD">Wizard</el-radio-button>
              </el-radio-group>
            </el-form-item>
            <el-form-item label="版本号"><el-input v-model="verForm.versionTag" placeholder="v1 / v2" /></el-form-item>
            <el-form-item label="绑定数据源">
              <el-select v-model="verForm.datasourceId" style="width: 100%">
                <el-option v-for="ds in datasources" :key="ds.id" :value="ds.id" :label="`${ds.name} (${ds.type})`" />
              </el-select>
            </el-form-item>
            <el-form-item label="主数据集 / 索引名"><el-input v-model="verForm.datasetName" /></el-form-item>
            <el-form-item label="响应缓存">
              <el-switch v-model="verForm.enableCache" active-text="开启 L1/L2" inactive-text="关闭" />
            </el-form-item>
          </div>

          <el-form-item v-if="verForm.queryMode === 'TEMPLATE'"
            label="动态 SQL / Elasticsearch Query DSL（支持 MyBatis <if>/<foreach> 与 #{param}，严禁 ${}）">
            <el-input v-model="verForm.queryTemplate" type="textarea" :rows="7" class="code-input" />
          </el-form-item>
          <div v-else class="create-grid">
            <el-form-item label="返回字段（逗号分隔）"><el-input v-model="verForm.selectFields" placeholder="id,order_no,amount" /></el-form-item>
            <el-form-item label="可排序字段"><el-input v-model="verForm.sortableFields" placeholder="id,created_at" /></el-form-item>
            <el-form-item label="默认排序字段"><el-input v-model="verForm.defaultSortField" /></el-form-item>
            <el-form-item label="排序方向">
              <el-select v-model="verForm.defaultSortDirection"><el-option value="ASC" /><el-option value="DESC" /></el-select>
            </el-form-item>
          </div>

          <el-form-item label="响应 Schema（JSON Schema 对象，供 OpenAPI 使用）">
            <el-input v-model="verForm.responseSchemaText" type="textarea" :rows="4" class="code-input" />
          </el-form-item>
          <div class="create-grid">
            <el-form-item label="最大 Page Size"><el-input-number v-model="verForm.maxPageSize" :min="1" /></el-form-item>
            <el-form-item label="最大 Offset"><el-input-number v-model="verForm.maxOffset" :min="1" /></el-form-item>
            <el-form-item label="查询超时 (ms)"><el-input-number v-model="verForm.queryTimeoutMs" :min="100" :step="500" /></el-form-item>
            <el-form-item label="游标分页"><el-switch v-model="verForm.enableCursor" /></el-form-item>
          </div>
          <div v-if="verForm.enableCache" class="create-grid">
            <el-form-item label="L1 TTL (秒)"><el-input-number v-model="verForm.l1TtlSeconds" :min="1" /></el-form-item>
            <el-form-item label="L2 TTL (秒)"><el-input-number v-model="verForm.l2TtlSeconds" :min="1" /></el-form-item>
            <el-form-item label="Stale TTL (秒)"><el-input-number v-model="verForm.staleTtlSeconds" :min="0" /></el-form-item>
            <el-form-item label="缓存命中计配额"><el-switch v-model="verForm.cacheHitCountsQuota" /></el-form-item>
            <el-form-item label="陈旧缓存计配额"><el-switch v-model="verForm.staleCacheCountsQuota" /></el-form-item>
          </div>

          <div class="section-head">
            <span>入参校验契约（paramSchema，限流与扣配额前自动校验）</span>
            <el-button v-if="versionEditable" size="small" plain :icon="Plus" @click="addParamRow">添加参数</el-button>
          </div>
          <el-table :data="verForm.params" size="small" border style="margin-bottom: 16px" empty-text="无声明参数">
            <el-table-column label="参数名" min-width="120">
              <template #default="{ row }"><el-input v-model="row.name" size="small" placeholder="status" /></template>
            </el-table-column>
            <el-table-column label="类型" width="120">
              <template #default="{ row }">
                <el-select v-model="row.type" size="small">
                  <el-option value="STRING" label="STRING" />
                  <el-option value="INTEGER" label="INTEGER" />
                  <el-option value="NUMBER" label="NUMBER" />
                  <el-option value="BOOLEAN" label="BOOLEAN" />
                  <el-option value="ARRAY" label="ARRAY" />
                </el-select>
              </template>
            </el-table-column>
            <el-table-column label="必填" width="70" align="center">
              <template #default="{ row }"><el-checkbox v-model="row.required" /></template>
            </el-table-column>
            <el-table-column label="默认值" min-width="100">
              <template #default="{ row }"><el-input v-model="row.defaultValue" size="small" placeholder="ARRAY 用逗号分隔" /></template>
            </el-table-column>
            <el-table-column label="正则约束" min-width="130">
              <template #default="{ row }"><el-input v-model="row.pattern" size="small" placeholder="可选" /></template>
            </el-table-column>
            <el-table-column v-if="versionEditable" label="" width="64" align="center">
              <template #default="{ $index }">
                <el-button link type="danger" size="small" @click="removeParamRow($index)">删除</el-button>
              </template>
            </el-table-column>
          </el-table>

          <div class="section-head">
            <span>字段脱敏规则（Dry-Run 与生产网关强制执行，零明文回显）</span>
            <el-button v-if="versionEditable" size="small" plain :icon="Plus" @click="addMaskingRow">添加脱敏字段</el-button>
          </div>
          <el-table :data="verForm.maskingRules" size="small" border empty-text="无脱敏规则">
            <el-table-column label="返回字段名" min-width="150">
              <template #default="{ row }"><el-input v-model="row.field" size="small" placeholder="customer_mobile" /></template>
            </el-table-column>
            <el-table-column label="脱敏策略" min-width="180">
              <template #default="{ row }">
                <el-select v-model="row.strategy" size="small" style="width: 100%">
                  <el-option value="MOBILE_PHONE" label="MOBILE_PHONE（手机号）" />
                  <el-option value="ID_CARD" label="ID_CARD（身份证）" />
                  <el-option value="EMAIL" label="EMAIL（邮箱）" />
                  <el-option value="BANK_CARD" label="BANK_CARD（银行卡）" />
                  <el-option value="CHINESE_NAME" label="CHINESE_NAME（中文姓名）" />
                  <el-option value="FIXED_PHONE" label="FIXED_PHONE（固定电话）" />
                  <el-option value="ADDRESS" label="ADDRESS（地址）" />
                  <el-option value="REGEX" label="REGEX（自定义正则）" />
                  <el-option value="FULL_MASK" label="FULL_MASK（全掩码）" />
                </el-select>
              </template>
            </el-table-column>
            <el-table-column label="正则 / 替换值" min-width="180">
              <template #default="{ row }">
                <template v-if="row.strategy === 'REGEX'">
                  <el-input v-model="row.regexPattern" size="small" placeholder="正则" style="margin-bottom: 4px" />
                  <el-input v-model="row.regexReplacement" size="small" placeholder="替换值，默认 ***" />
                </template>
                <span v-else>-</span>
              </template>
            </el-table-column>
            <el-table-column v-if="versionEditable" label="" width="64" align="center">
              <template #default="{ $index }">
                <el-button link type="danger" size="small" @click="removeMaskingRow($index)">删除</el-button>
              </template>
            </el-table-column>
          </el-table>
        </el-form>
      </el-card>

      <!-- Right 42%: Embedded Live Masked Dry-Run Console -->
      <el-card shadow="never" class="wb-right">
        <template #header>
          <div class="card-bar">
            <span class="title-md">实时脱敏试跑（Dry-Run）</span>
            <el-button
              type="primary"
              :icon="CaretRight"
              :loading="runningDryRun"
              :disabled="!currentVersion || dirty || !session.canDevelopCurrentWorkspace"
              @click="runDryRun"
            >
              运行试跑
            </el-button>
          </div>
        </template>

        <div class="dryrun-params">
          <div class="section-head">
            <span>调试参数（JSON）</span>
            <el-button link type="primary" size="small" @click="syncDryRunTemplateParams">从参数契约填充示例</el-button>
          </div>
          <el-input v-model="dryRunParamsText" type="textarea" :rows="4" class="code-input" />
        </div>

        <el-divider content-position="left">试跑结果（零明文回显）</el-divider>

        <div v-if="dryRunResult">
          <div class="result-meta">
            <el-tag type="success">耗时 {{ dryRunResult.queryLatencyMs }} ms</el-tag>
            <el-tag type="info">返回 {{ dryRunResult.rows.length }} 行</el-tag>
            <el-tag v-for="d in dryRunResult.maskingDiagnostics" :key="d.field" type="warning">
              脱敏命中：{{ d.field }} ({{ d.strategy }}, {{ d.matchedRows }} 行)
            </el-tag>
            <el-radio-group v-model="dryRunViewMode" size="small" style="margin-left: auto">
              <el-radio-button value="table">表格</el-radio-button>
              <el-radio-button value="json">JSON</el-radio-button>
            </el-radio-group>
          </div>

          <div class="rendered-sql">
            <span class="label">渲染语句：</span><code>{{ dryRunResult.renderedQuery }}</code>
          </div>

          <el-table
            v-if="dryRunViewMode === 'table'"
            :data="dryRunResult.rows"
            size="small"
            border
            max-height="360"
            empty-text="查询返回 0 行"
          >
            <el-table-column v-for="col in dryRunColumns" :key="col" :prop="col" :label="col" min-width="110" show-overflow-tooltip />
          </el-table>
          <pre v-else class="json-preview">{{ JSON.stringify(dryRunResult.rows, null, 2) }}</pre>
        </div>
        <el-empty v-else :description="currentVersion ? '点击右上角「运行试跑」查看实时脱敏结果' : '请先保存草稿版本后再执行试跑'" :image-size="72" />
      </el-card>
    </div>
  </div>
</template>

<style scoped>
.card-bar { display: flex; justify-content: space-between; align-items: center; gap: 12px; flex-wrap: wrap; }
.card-actions { display: flex; align-items: center; gap: 8px; flex-wrap: wrap; }
.list-search { width: 240px; }
.title-lg { font-weight: 600; font-size: 16px; }
.title-md { font-weight: 600; font-size: 15px; }
.sub-hint { margin-left: 10px; font-size: 12px; color: var(--el-text-color-secondary); }
.inline-create-box {
  margin-bottom: 16px;
  padding: 16px;
  background: #f8fbff;
  border: 1px solid #bae0ff;
  border-radius: 8px;
}
.inline-create-title { font-weight: 600; margin-bottom: 12px; color: #1677ff; }
.api-category-layout {
  display: grid;
  grid-template-columns: 224px minmax(0, 1fr);
  gap: 16px;
  align-items: start;
  margin-bottom: 14px;
  transition: grid-template-columns 0.2s ease;
}
.api-category-layout.cat-collapsed { grid-template-columns: 56px minmax(0, 1fr); }
.api-category-main { display: flex; flex-direction: column; gap: 14px; min-width: 0; }
.api-category-main .inline-create-box { margin-bottom: 0; }
.batch-category-bar {
  display: flex; align-items: center; gap: 10px; flex-wrap: wrap;
  padding: 10px 12px; background: #f0f7ff; border: 1px solid #bae0ff; border-radius: 8px;
}
@media (max-width: 900px) {
  .api-category-layout, .api-category-layout.cat-collapsed { grid-template-columns: minmax(0, 1fr); }
}
@media (max-width: 600px) {
  .card-actions, .list-search { width: 100%; }
  .card-actions .el-button { flex: 1; }
  .wb-topbar .card-actions .el-button { flex: none; }
  .sub-hint { display: block; margin: 4px 0 0; }
  .section-head { align-items: flex-start; gap: 8px; flex-wrap: wrap; }
}
.cat-inline-add { display: flex; flex-direction: column; gap: 8px; }
.cat-inline-add .el-button { margin: 0; }
.cat-inline-add-actions { display: flex; gap: 8px; }
.create-grid { display: grid; grid-template-columns: repeat(3, minmax(0, 1fr)); gap: 0 16px; }
.full-width { grid-column: 1 / -1; }
.workbench-page { display: flex; flex-direction: column; gap: 14px; }
.version-pills { display: flex; gap: 6px; flex-wrap: wrap; }
.wb-split { display: grid; grid-template-columns: 1.35fr 1fr; gap: 16px; align-items: start; }
.meta-grid { display: grid; grid-template-columns: repeat(3, minmax(0, 1fr)); gap: 0 12px; }
.section-head { display: flex; justify-content: space-between; align-items: center; margin-bottom: 8px; font-size: 13px; font-weight: 500; }
.code-input :deep(textarea) { font-family: ui-monospace, SFMono-Regular, Menlo, Monaco, Consolas, monospace; font-size: 13px; }
.result-meta { display: flex; align-items: center; gap: 8px; flex-wrap: wrap; margin-bottom: 10px; }
.rendered-sql {
  padding: 8px 10px; margin-bottom: 10px; background: #fafafa;
  border: 1px solid #f0f0f0; border-radius: 6px; font-size: 12px; word-break: break-all;
}
.rendered-sql .label { color: var(--el-text-color-secondary); }
.json-preview {
  max-height: 360px; overflow: auto; padding: 12px; background: #fafafa;
  border: 1px solid #f0f0f0; border-radius: 6px; font-size: 12px; margin: 0;
}
</style>
