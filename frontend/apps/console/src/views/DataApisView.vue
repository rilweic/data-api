<script setup lang="ts">
import type { ApiVersionItem, DataApiItem, DatasourceItem, DryRunResult } from '@data-api/shared'
import { ElMessage } from 'element-plus'
import { onMounted, reactive, ref } from 'vue'
import { consoleApi } from '@/api'

const apis = ref<DataApiItem[]>([])
const datasources = ref<DatasourceItem[]>([])
const versions = ref<ApiVersionItem[]>([])
const selectedApi = ref<DataApiItem | null>(null)
const dryRunResult = ref<DryRunResult | null>(null)
const createDialog = ref(false)
const versionDialog = ref(false)
const dryRunDialog = ref(false)

const form = reactive({
  workspaceId: 1,
  code: '',
  name: '',
  httpMethod: 'GET' as 'GET' | 'POST',
  apiPath: '/orders/list',
  accessLevel: 'RESTRICTED' as 'OPEN' | 'RESTRICTED',
})

const verForm = reactive({
  datasourceId: undefined as number | undefined,
  versionTag: 'v1',
  queryMode: 'TEMPLATE' as 'WIZARD' | 'TEMPLATE',
  datasetName: 'demo_orders',
  queryTemplate: 'SELECT id, order_no, customer_mobile, amount, status FROM demo_orders WHERE 1=1 <if test="status != null">AND status = #{status}</if>',
  maskingField: 'customer_mobile',
  maskingStrategy: 'MOBILE_PHONE',
  enableCache: true,
})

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
  await consoleApi.post('/v1/apis', form)
  ElMessage.success('Data API 创建成功')
  createDialog.value = false
  await loadApis()
}

async function selectApi(api: DataApiItem) {
  selectedApi.value = api
  const { data } = await consoleApi.get(`/v1/apis/${api.id}/versions`)
  versions.value = data.data || []
}

async function createVersion() {
  if (!selectedApi.value || !verForm.datasourceId) return
  const maskingRules = verForm.maskingField
    ? JSON.stringify([{ field: verForm.maskingField, strategy: verForm.maskingStrategy }])
    : '[]'
  const cacheConfig = JSON.stringify({
    enabled: verForm.enableCache,
    l1Enabled: verForm.enableCache,
    l1TtlSeconds: 30,
    l2TtlSeconds: 60,
    staleTtlSeconds: 300,
    cacheHitCountsQuota: true,
  })
  await consoleApi.post(`/v1/apis/${selectedApi.value.id}/versions`, {
    datasourceId: verForm.datasourceId,
    versionTag: verForm.versionTag,
    queryMode: verForm.queryMode,
    datasetName: verForm.datasetName,
    queryTemplate: verForm.queryTemplate,
    cacheConfig,
    maskingRules,
  })
  ElMessage.success(`草稿版本 ${verForm.versionTag} 创建成功`)
  versionDialog.value = false
  await selectApi(selectedApi.value)
}

async function publishVersion(ver: ApiVersionItem) {
  await consoleApi.post(`/v1/api-versions/${ver.id}/publish`)
  ElMessage.success(`版本 ${ver.versionTag} 已发布并广播至数据面`)
  if (selectedApi.value) await selectApi(selectedApi.value)
}

async function runDryRun(ver: ApiVersionItem) {
  const { data } = await consoleApi.post(`/v1/api-versions/${ver.id}/dry-run`, {})
  dryRunResult.value = data.data
  dryRunDialog.value = true
}

onMounted(loadApis)
</script>

<template>
  <el-card shadow="never">
    <template #header>
      <div class="card-bar">
        <span>Data API 列表（点击行管理版本）</span>
        <el-button type="primary" @click="createDialog = true">新建 Data API</el-button>
      </div>
    </template>

    <el-table :data="apis" class="clickable" @row-click="selectApi" empty-text="暂无 Data API">
      <el-table-column prop="code" label="编码" width="160" />
      <el-table-column prop="name" label="名称" min-width="180" />
      <el-table-column prop="httpMethod" label="方法" width="90">
        <template #default="{ row }">
          <el-tag :type="row.httpMethod === 'GET' ? 'primary' : 'warning'">{{ row.httpMethod }}</el-tag>
        </template>
      </el-table-column>
      <el-table-column prop="apiPath" label="路径" min-width="200">
        <template #default="{ row }"><code>{{ row.apiPath }}</code></template>
      </el-table-column>
      <el-table-column prop="accessLevel" label="授权策略" width="120" />
      <el-table-column prop="driftStatus" label="Schema 状态" width="140">
        <template #default="{ row }">
          <el-tag :type="row.driftStatus === 'NORMAL' ? 'success' : 'danger'">{{ row.driftStatus }}</el-tag>
        </template>
      </el-table-column>
    </el-table>
  </el-card>

  <el-card v-if="selectedApi" shadow="never" style="margin-top: 16px">
    <template #header>
      <div class="card-bar">
        <span>版本列表 — {{ selectedApi.name }} (<code>{{ selectedApi.apiPath }}</code>)</span>
        <el-button type="primary" plain @click="versionDialog = true">新建草稿版本</el-button>
      </div>
    </template>
    <el-table :data="versions" empty-text="暂无版本，点击右上角创建 v1">
      <el-table-column prop="versionTag" label="版本" width="100" />
      <el-table-column prop="datasourceId" label="绑定数据源 ID" width="130" />
      <el-table-column prop="queryMode" label="查询模式" width="120" />
      <el-table-column prop="referencedDatasets" label="涉及数据集" min-width="180" />
      <el-table-column prop="status" label="状态" width="120">
        <template #default="{ row }">
          <el-tag :type="row.status === 'PUBLISHED' ? 'success' : 'info'">{{ row.status }}</el-tag>
        </template>
      </el-table-column>
      <el-table-column label="操作" width="200">
        <template #default="{ row }">
          <el-button link type="primary" @click="runDryRun(row)">脱敏试跑</el-button>
          <el-button v-if="row.status === 'DRAFT'" link type="success" @click="publishVersion(row)">发布</el-button>
        </template>
      </el-table-column>
    </el-table>
  </el-card>

  <el-dialog v-model="createDialog" title="新建 Data API" width="520px">
    <el-form :model="form" label-width="100px">
      <el-form-item label="编码"><el-input v-model="form.code" placeholder="如 order_search" /></el-form-item>
      <el-form-item label="名称"><el-input v-model="form.name" placeholder="如 订单分页查询" /></el-form-item>
      <el-form-item label="HTTP 方法">
        <el-radio-group v-model="form.httpMethod">
          <el-radio-button value="GET">GET</el-radio-button>
          <el-radio-button value="POST">POST</el-radio-button>
        </el-radio-group>
      </el-form-item>
      <el-form-item label="路径"><el-input v-model="form.apiPath" placeholder="/orders/search" /></el-form-item>
      <el-form-item label="授权策略">
        <el-select v-model="form.accessLevel" style="width: 100%">
          <el-option value="RESTRICTED" label="RESTRICTED（人工审批）" />
          <el-option value="OPEN" label="OPEN（自动审批）" />
        </el-select>
      </el-form-item>
    </el-form>
    <template #footer>
      <el-button @click="createDialog = false">取消</el-button>
      <el-button type="primary" @click="createApi">创建</el-button>
    </template>
  </el-dialog>

  <el-dialog v-model="versionDialog" title="新建草稿版本（绑定 Datasource & 脱敏规则）" width="680px">
    <el-form :model="verForm" label-width="120px">
      <el-form-item label="版本号"><el-input v-model="verForm.versionTag" placeholder="v1 / v2" /></el-form-item>
      <el-form-item label="绑定数据源">
        <el-select v-model="verForm.datasourceId" style="width: 100%">
          <el-option v-for="ds in datasources" :key="ds.id" :value="ds.id" :label="`${ds.name} (${ds.type})`" />
        </el-select>
      </el-form-item>
      <el-form-item label="数据集/索引名"><el-input v-model="verForm.datasetName" /></el-form-item>
      <el-form-item label="动态 SQL / DSL">
        <el-input v-model="verForm.queryTemplate" type="textarea" :rows="5" style="font-family: monospace" />
      </el-form-item>
      <el-form-item label="脱敏字段名"><el-input v-model="verForm.maskingField" placeholder="可选，如 customer_mobile" /></el-form-item>
      <el-form-item label="脱敏策略">
        <el-select v-model="verForm.maskingStrategy" style="width: 100%">
          <el-option value="MOBILE_PHONE" label="MOBILE_PHONE（手机号）" />
          <el-option value="ID_CARD" label="ID_CARD（身份证）" />
          <el-option value="EMAIL" label="EMAIL（邮箱）" />
          <el-option value="BANK_CARD" label="BANK_CARD（银行卡）" />
          <el-option value="FULL_MASK" label="FULL_MASK（全掩码）" />
        </el-select>
      </el-form-item>
      <el-form-item label="启用响应缓存"><el-switch v-model="verForm.enableCache" /></el-form-item>
    </el-form>
    <template #footer>
      <el-button @click="versionDialog = false">取消</el-button>
      <el-button type="primary" @click="createVersion">保存草稿</el-button>
    </template>
  </el-dialog>

  <el-dialog v-model="dryRunDialog" title="受控脱敏试跑结果（零明文回显）" width="760px">
    <div v-if="dryRunResult">
      <el-descriptions :column="2" border style="margin-bottom: 12px">
        <el-descriptions-item label="查询耗时">{{ dryRunResult.queryLatencyMs }} ms</el-descriptions-item>
        <el-descriptions-item label="返回条数">{{ dryRunResult.rows.length }}</el-descriptions-item>
        <el-descriptions-item label="渲染查询" :span="2"><code>{{ dryRunResult.renderedQuery }}</code></el-descriptions-item>
      </el-descriptions>
      <div v-if="dryRunResult.maskingDiagnostics.length" style="margin-bottom: 12px">
        <el-tag v-for="d in dryRunResult.maskingDiagnostics" :key="d.field" type="warning" style="margin-right: 8px">
          脱敏命中：{{ d.field }} ({{ d.strategy }}, {{ d.matchedRows }} 行)
        </el-tag>
      </div>
      <pre class="json-preview">{{ JSON.stringify(dryRunResult.rows, null, 2) }}</pre>
    </div>
  </el-dialog>
</template>

<style scoped>
.card-bar { display: flex; justify-content: space-between; align-items: center; }
.json-preview {
  max-height: 360px; overflow: auto; padding: 12px; background: #fafafa;
  border: 1px solid #f0f0f0; border-radius: 6px; font-size: 12px;
}
</style>
