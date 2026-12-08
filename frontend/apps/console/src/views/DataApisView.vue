<script setup lang="ts">
import type { ApiVersionItem, DataApiItem, DatasourceItem, DryRunResult } from '@data-api/shared'
import { ArrowLeft, CaretRight, Plus, Promotion, Search } from '@element-plus/icons-vue'
import { ElMessage } from 'element-plus'
import { computed, onMounted, reactive, ref } from 'vue'
import { consoleApi } from '@/api'

interface ParamDef {
  name: string
  type: 'STRING' | 'INTEGER' | 'NUMBER' | 'BOOLEAN'
  required: boolean
  defaultValue: string
}

interface MaskingDef {
  field: string
  strategy: 'MOBILE_PHONE' | 'ID_CARD' | 'EMAIL' | 'BANK_CARD' | 'FULL_MASK'
}

const apis = ref<DataApiItem[]>([])
const datasources = ref<DatasourceItem[]>([])
const versions = ref<ApiVersionItem[]>([])
const selectedApi = ref<DataApiItem | null>(null)
const selectedVersionId = ref<number | 'new' | null>(null)
const keyword = ref('')
const showCreateApiPanel = ref(false)
const creatingApi = ref(false)
const savingVersion = ref(false)
const publishing = ref(false)
const runningDryRun = ref(false)

const dryRunParamsText = ref('{\n  "status": "PAID"\n}')
const dryRunViewMode = ref<'table' | 'json'>('table')
const dryRunResult = ref<DryRunResult | null>(null)

const apiForm = reactive({
  workspaceId: 1,
  code: '',
  name: '',
  description: '',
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
  params: [{ name: 'status', type: 'STRING', required: false, defaultValue: 'PAID' }] as ParamDef[],
  maskingRules: [{ field: 'customer_mobile', strategy: 'MOBILE_PHONE' }] as MaskingDef[],
  enableCache: true,
})

const filteredApis = computed(() => {
  const kw = keyword.value.trim().toLowerCase()
  if (!kw) return apis.value
  return apis.value.filter(
    (a) =>
      a.name.toLowerCase().includes(kw) ||
      a.code.toLowerCase().includes(kw) ||
      a.apiPath.toLowerCase().includes(kw),
  )
})

const currentVersion = computed(() =>
  typeof selectedVersionId.value === 'number'
    ? versions.value.find((v) => v.id === selectedVersionId.value) || null
    : null,
)

const isNewVersionMode = computed(() => selectedVersionId.value === 'new')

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
  const [apiRes, dsRes] = await Promise.all([
    consoleApi.get('/v1/workspaces/1/apis'),
    consoleApi.get('/v1/workspaces/1/datasources'),
  ])
  apis.value = apiRes.data.data || []
  datasources.value = dsRes.data.data || []
  if (!verForm.datasourceId && datasources.value.length > 0) {
    verForm.datasourceId = datasources.value[0].id
  }
}

async function createApi() {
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

async function openWorkbench(api: DataApiItem) {
  selectedApi.value = api
  dryRunResult.value = null
  const { data } = await consoleApi.get(`/v1/apis/${api.id}/versions`)
  versions.value = data.data || []
  if (versions.value.length > 0) {
    selectVersion(versions.value[0])
  } else {
    startNewDraftVersion()
  }
}

function backToList() {
  selectedApi.value = null
  selectedVersionId.value = null
  dryRunResult.value = null
}

function selectVersion(ver: ApiVersionItem) {
  selectedVersionId.value = ver.id
  verForm.datasourceId = ver.datasourceId
  verForm.versionTag = ver.versionTag
  verForm.queryMode = ver.queryMode
  verForm.datasetName = ver.datasetName || ''
  verForm.queryTemplate = ver.queryTemplate || ''
  const parsedParams = parseJsonSafe<Array<{ name: string; type?: string; required?: boolean; defaultValue?: unknown }>>(
    ver.paramSchema,
    [],
  )
  verForm.params = parsedParams.map((p) => ({
    name: p.name,
    type: (p.type as ParamDef['type']) || 'STRING',
    required: Boolean(p.required),
    defaultValue: p.defaultValue !== undefined && p.defaultValue !== null ? String(p.defaultValue) : '',
  }))
  verForm.maskingRules = parseJsonSafe<MaskingDef[]>(ver.maskingRules, [])
  const cacheCfg = parseJsonSafe<{ enabled?: boolean }>(ver.cacheConfig, { enabled: true })
  verForm.enableCache = Boolean(cacheCfg.enabled)
  syncDryRunTemplateParams()
}

function startNewDraftVersion() {
  selectedVersionId.value = 'new'
  const nextNum = versions.value.length + 1
  verForm.versionTag = `v${nextNum}`
  if (!verForm.datasourceId && datasources.value.length > 0) {
    verForm.datasourceId = datasources.value[0].id
  }
  syncDryRunTemplateParams()
}

function syncDryRunTemplateParams() {
  const sample: Record<string, unknown> = {}
  for (const p of verForm.params) {
    if (!p.name.trim()) continue
    if (p.defaultValue !== '') {
      sample[p.name] = p.type === 'INTEGER' || p.type === 'NUMBER' ? Number(p.defaultValue) : p.defaultValue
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
  verForm.params.push({ name: '', type: 'STRING', required: false, defaultValue: '' })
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
  savingVersion.value = true
  try {
    const cleanParams = verForm.params
      .filter((p) => p.name.trim())
      .map((p) => ({
        name: p.name.trim(),
        type: p.type,
        required: p.required,
        ...(p.defaultValue !== '' ? { defaultValue: p.defaultValue } : {}),
      }))
    const cleanMasking = verForm.maskingRules.filter((m) => m.field.trim())
    const cacheConfig = JSON.stringify({
      enabled: verForm.enableCache,
      l1Enabled: verForm.enableCache,
      l1TtlSeconds: 30,
      l2TtlSeconds: 60,
      staleTtlSeconds: 300,
      cacheHitCountsQuota: true,
    })
    const { data } = await consoleApi.post(`/v1/apis/${selectedApi.value.id}/versions`, {
      datasourceId: verForm.datasourceId,
      versionTag: verForm.versionTag,
      queryMode: verForm.queryMode,
      datasetName: verForm.datasetName,
      queryTemplate: verForm.queryTemplate,
      paramSchema: JSON.stringify(cleanParams),
      cacheConfig,
      maskingRules: JSON.stringify(cleanMasking),
    })
    ElMessage.success(`草稿版本 ${verForm.versionTag} 已创建，可直接点击右侧「运行脱敏试跑」验证`)
    await openWorkbench(selectedApi.value)
    if (data.data?.id) {
      const created = versions.value.find((v) => v.id === data.data.id)
      if (created) selectVersion(created)
    }
  } finally {
    savingVersion.value = false
  }
}

async function publishCurrentVersion() {
  if (!currentVersion.value || !selectedApi.value) return
  publishing.value = true
  try {
    await consoleApi.post(`/v1/api-versions/${currentVersion.value.id}/publish`)
    ElMessage.success(`版本 ${currentVersion.value.versionTag} 已发布并热广播至数据面`)
    await openWorkbench(selectedApi.value)
  } finally {
    publishing.value = false
  }
}

async function runDryRun() {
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
  try {
    const { data } = await consoleApi.post(`/v1/api-versions/${currentVersion.value.id}/dry-run`, parsedParams)
    dryRunResult.value = data.data
  } finally {
    runningDryRun.value = false
  }
}

onMounted(loadApis)
</script>

<template>
  <!-- Mode 1: API Directory + Inline Collapsible Quick-Create Panel (Zero Modals!) -->
  <div v-if="!selectedApi">
    <el-card shadow="never">
      <template #header>
        <div class="card-bar">
          <div>
            <span class="title-lg">Data API 列表</span>
            <span class="sub-hint">点击任意行进入全页版本设计与实时脱敏调试工作台</span>
          </div>
          <div style="display: flex; gap: 8px">
            <el-input v-model="keyword" placeholder="搜索名称 / 编码 / 路径" clearable :prefix-icon="Search" style="width: 240px" />
            <el-button type="primary" :icon="Plus" @click="showCreateApiPanel = !showCreateApiPanel">
              {{ showCreateApiPanel ? '收起新建表单' : '新建 Data API' }}
            </el-button>
          </div>
        </div>
      </template>

      <div v-if="showCreateApiPanel" class="inline-create-box">
        <div class="inline-create-title">快速注册 Data API（创建后直接进入 SQL/DSL 与脱敏试跑工作台）</div>
        <el-form :model="apiForm" label-position="top">
          <div class="create-grid">
            <el-form-item label="编码"><el-input v-model="apiForm.code" placeholder="如 order_search" /></el-form-item>
            <el-form-item label="名称"><el-input v-model="apiForm.name" placeholder="如 订单分页查询" /></el-form-item>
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
            <el-form-item label="说明"><el-input v-model="apiForm.description" placeholder="可选，接口用途说明" /></el-form-item>
          </div>
          <div style="display: flex; justify-content: flex-end; gap: 8px">
            <el-button @click="showCreateApiPanel = false">取消</el-button>
            <el-button type="primary" :loading="creatingApi" @click="createApi">创建并进入设计工作台</el-button>
          </div>
        </el-form>
      </div>

      <el-table :data="filteredApis" class="clickable" @row-click="openWorkbench" empty-text="暂无 Data API">
        <el-table-column prop="code" label="编码" width="170" />
        <el-table-column prop="name" label="名称" min-width="180" />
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
    </el-card>
  </div>

  <!-- Mode 2: Full-Page Split API Design & Live Dry-Run Workbench (Zero Modals!) -->
  <div v-else class="workbench-page">
    <el-card shadow="never" class="wb-topbar">
      <div class="card-bar">
        <div style="display: flex; align-items: center; gap: 12px; flex-wrap: wrap">
          <el-button :icon="ArrowLeft" @click="backToList">返回列表</el-button>
          <span class="title-lg">{{ selectedApi.name }}</span>
          <el-tag :type="selectedApi.httpMethod === 'GET' ? 'primary' : 'warning'">{{ selectedApi.httpMethod }}</el-tag>
          <code>{{ selectedApi.apiPath }}</code>
          <el-divider direction="vertical" />
          <div class="version-pills">
            <el-button
              v-for="v in versions"
              :key="v.id"
              size="small"
              :type="selectedVersionId === v.id ? 'primary' : 'default'"
              @click="selectVersion(v)"
            >
              {{ v.versionTag }} · {{ v.status === 'PUBLISHED' ? '已发布' : '草稿' }}
            </el-button>
            <el-button
              size="small"
              :type="isNewVersionMode ? 'primary' : 'default'"
              plain
              :icon="Plus"
              @click="startNewDraftVersion"
            >
              新建草稿版本
            </el-button>
          </div>
        </div>

        <div style="display: flex; gap: 8px">
          <el-button v-if="isNewVersionMode" type="primary" :loading="savingVersion" @click="createVersion">
            保存草稿版本
          </el-button>
          <el-button
            v-if="currentVersion && currentVersion.status === 'DRAFT'"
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
              {{ currentVersion.status === 'PUBLISHED' ? '已发布（契约只读，变更请新建版本）' : '草稿态' }}
            </el-tag>
          </div>
        </template>

        <el-form :model="verForm" label-position="top" :disabled="!isNewVersionMode">
          <div class="meta-grid">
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

          <el-form-item label="动态 SQL / Elasticsearch Query DSL（支持 MyBatis <if>/<foreach> 与 #{param}，严禁 ${}）">
            <el-input v-model="verForm.queryTemplate" type="textarea" :rows="7" class="code-input" />
          </el-form-item>

          <div class="section-head">
            <span>入参校验契约（paramSchema，限流与扣配额前自动校验）</span>
            <el-button v-if="isNewVersionMode" size="small" plain :icon="Plus" @click="addParamRow">添加参数</el-button>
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
                </el-select>
              </template>
            </el-table-column>
            <el-table-column label="必填" width="70" align="center">
              <template #default="{ row }"><el-checkbox v-model="row.required" /></template>
            </el-table-column>
            <el-table-column label="默认值" min-width="100">
              <template #default="{ row }"><el-input v-model="row.defaultValue" size="small" placeholder="可选" /></template>
            </el-table-column>
            <el-table-column v-if="isNewVersionMode" label="" width="64" align="center">
              <template #default="{ $index }">
                <el-button link type="danger" size="small" @click="removeParamRow($index)">删除</el-button>
              </template>
            </el-table-column>
          </el-table>

          <div class="section-head">
            <span>字段脱敏规则（Dry-Run 与生产网关强制执行，零明文回显）</span>
            <el-button v-if="isNewVersionMode" size="small" plain :icon="Plus" @click="addMaskingRow">添加脱敏字段</el-button>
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
                  <el-option value="FULL_MASK" label="FULL_MASK（全掩码）" />
                </el-select>
              </template>
            </el-table-column>
            <el-table-column v-if="isNewVersionMode" label="" width="64" align="center">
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
              :disabled="!currentVersion"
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
.create-grid { display: grid; grid-template-columns: repeat(3, minmax(0, 1fr)); gap: 0 16px; }
.workbench-page { display: flex; flex-direction: column; gap: 14px; }
.version-pills { display: flex; gap: 6px; flex-wrap: wrap; }
.wb-split { display: grid; grid-template-columns: 1.35fr 1fr; gap: 16px; align-items: start; }
.meta-grid { display: grid; grid-template-columns: 1fr 2fr 1.6fr 1.2fr; gap: 0 12px; }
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
