<script setup lang="ts">
import type { DatasourceItem } from '@data-api/shared'
import { Plus, Refresh, Search } from '@element-plus/icons-vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { computed, nextTick, reactive, ref, watch } from 'vue'
import { onBeforeRouteLeave } from 'vue-router'
import { consoleApi } from '@/api'
import { useSessionStore } from '@/stores/session'

const session = useSessionStore()
const list = ref<DatasourceItem[]>([])
const datasets = ref<{ id?: number; datasetName: string; datasetType: string }[]>([])
const selectedDatasetsToAdd = ref<string[]>([])
const databaseOptions = ref<string[]>([])
const discoveryDatabase = ref('')
const datasetPattern = ref('')
const discovering = ref(false)
const dirty = ref(false)
const restoring = ref(false)
const loading = ref(false)
const saving = ref(false)
const syncing = ref(false)
const keyword = ref('')
const mode = ref<'create' | 'edit'>('create')
const selectedId = ref<number | null>(null)
const newDatasetInput = ref('')

const form = reactive({
  workspaceId: 1,
  code: '',
  name: '',
  type: 'MYSQL' as 'MYSQL' | 'ELASTICSEARCH',
  host: '127.0.0.1',
  port: 3306,
  database: '',
  esNodes: 'http://127.0.0.1:9200',
  username: 'root',
  password: '',
  allowedDatasets: [] as string[],
  clusterMaxConcurrent: 20,
})

const filteredList = computed(() => {
  const kw = keyword.value.trim().toLowerCase()
  if (!kw) return list.value
  return list.value.filter(
    (d) =>
      d.name.toLowerCase().includes(kw) ||
      d.code.toLowerCase().includes(kw) ||
      d.type.toLowerCase().includes(kw),
  )
})

const selectedDatasource = computed(() => list.value.find((d) => d.id === selectedId.value) || null)
const REGEX_MAX_LENGTH = 80
const UNSAFE_REGEX_QUANTIFIER = /\([^()]*[*+][^()]*\)\s*[*+{]|\([^()]*\{\d+(,\d*)?\}[^()]*\)\s*[*+{]/

function regexSafetyError(pattern: string): string {
  if (pattern.length > REGEX_MAX_LENGTH) return `正则长度不能超过 ${REGEX_MAX_LENGTH} 个字符`
  if (UNSAFE_REGEX_QUANTIFIER.test(pattern)) return '正则包含嵌套量词，可能造成页面卡顿，请改写'
  return ''
}

const datasetNameFilter = computed(() => {
  const pattern = datasetPattern.value.trim()
  if (!pattern) return { regex: null as RegExp | null, error: '' }
  const safetyError = regexSafetyError(pattern)
  if (safetyError) return { regex: null as RegExp | null, error: safetyError }
  try {
    return { regex: new RegExp(pattern, 'i'), error: '' }
  } catch {
    return { regex: null as RegExp | null, error: '正则表达式无效，请检查括号、转义和量词' }
  }
})
const filteredDatasets = computed(() => {
  if (datasetNameFilter.value.error) return []
  if (!datasetNameFilter.value.regex) return datasets.value
  return datasets.value.filter((dataset) => datasetNameFilter.value.regex!.test(dataset.datasetName))
})

function parseJsonSafe<T>(raw: string | undefined, fallback: T): T {
  if (!raw) return fallback
  try {
    return JSON.parse(raw) as T
  } catch {
    return fallback
  }
}

async function confirmDiscard() {
  if (!dirty.value) return true
  try {
    await ElMessageBox.confirm('当前修改尚未保存，确定放弃吗？', '未保存的修改', {
      type: 'warning', confirmButtonText: '放弃修改', cancelButtonText: '继续编辑',
    })
    return true
  } catch {
    return false
  }
}

async function resetToCreate() {
  if (!(await confirmDiscard())) return
  restoring.value = true
  mode.value = 'create'
  selectedId.value = null
  form.code = ''
  form.name = ''
  form.type = 'MYSQL'
  form.host = '127.0.0.1'
  form.port = 3306
  form.database = ''
  form.esNodes = 'http://127.0.0.1:9200'
  form.username = 'root'
  form.password = ''
  form.allowedDatasets = []
  form.clusterMaxConcurrent = 20
  newDatasetInput.value = ''
  selectedDatasetsToAdd.value = []
  databaseOptions.value = []
  discoveryDatabase.value = ''
  datasetPattern.value = ''
  form.workspaceId = session.currentWorkspaceId || 1
  datasets.value = []
  dirty.value = false
  await nextTick()
  restoring.value = false
}

async function loadDatasets(id: number) {
  const { data } = await consoleApi.get(`/v1/datasources/${id}/datasets`)
  datasets.value = data.data || []
}

async function selectDatasource(ds: DatasourceItem) {
  if (mode.value === 'edit' && selectedId.value === ds.id) return
  if (!(await confirmDiscard())) return
  restoring.value = true
  mode.value = 'edit'
  selectedId.value = ds.id
  form.code = ds.code
  form.name = ds.name
  form.type = ds.type
  const ep = parseJsonSafe<{ host?: string; port?: number; database?: string; nodes?: string[] }>(ds.endpointConfig, {})
  form.host = ep.host || '127.0.0.1'
  form.port = ep.port || 3306
  form.database = ep.database || ''
  form.esNodes = (ep.nodes || ['http://127.0.0.1:9200']).join(', ')
  form.username = ''
  form.password = ''
  form.allowedDatasets = parseJsonSafe<string[]>(ds.allowedDatasets, [])
  const budget = parseJsonSafe<{ clusterMaxConcurrent?: number }>(ds.budgetConfig, {})
  form.clusterMaxConcurrent = budget.clusterMaxConcurrent || 20
  newDatasetInput.value = ''
  selectedDatasetsToAdd.value = []
  databaseOptions.value = []
  discoveryDatabase.value = form.database
  datasetPattern.value = ''
  datasets.value = []
  dirty.value = false
  await loadDatasets(ds.id)
  await nextTick()
  restoring.value = false
}

function addDatasets(items: string[]) {
  for (const item of items) {
    const normalized = item.trim()
    if (normalized && !form.allowedDatasets.includes(normalized)) {
      form.allowedDatasets.push(normalized)
    }
  }
}

function addDatasetTag() {
  addDatasets(newDatasetInput.value.split(/[,，\s]+/).filter(Boolean))
  newDatasetInput.value = ''
}

function qualifyDiscoveredDataset(datasetName: string) {
  const name = datasetName.trim()
  if (!name || name.includes('.')) return name
  const source = (discoveryDatabase.value || form.database || '').trim()
  if (source && form.database && source.toLowerCase() !== form.database.toLowerCase()) {
    return `${source}.${name}`
  }
  return name
}

function addSelectedDatasets() {
  addDatasets(selectedDatasetsToAdd.value.map(qualifyDiscoveredDataset))
  selectedDatasetsToAdd.value = []
}

function addAllMatchingDatasets() {
  const matches = filteredDatasets.value
  if (matches.length > 200) ElMessage.warning('单次最多添加 200 个 Dataset，请缩小筛选范围')
  addDatasets(matches.slice(0, 200).map((dataset) => qualifyDiscoveredDataset(dataset.datasetName)))
  selectedDatasetsToAdd.value = []
}

function onDefaultDatabaseChange() {
  discoveryDatabase.value = form.database
  datasets.value = []
  selectedDatasetsToAdd.value = []
}

async function discoverMysql() {
  discovering.value = true
  try {
    const sourceDatabase = discoveryDatabase.value || form.database
    const { data } = await consoleApi.post('/v1/datasources/discover-mysql', {
      workspaceId: form.workspaceId,
      datasourceId: selectedId.value || undefined,
      endpointConfig: { host: form.host, port: form.port, database: sourceDatabase },
      username: form.username || undefined,
      password: form.password || undefined,
    })
    databaseOptions.value = data.data.databases || []
    if (sourceDatabase) {
      datasets.value = data.data.datasets || []
      selectedDatasetsToAdd.value = []
      ElMessage.success(`已从 ${sourceDatabase} 加载 ${datasets.value.length} 个 Dataset`)
    } else {
      ElMessage.success(`已加载 ${databaseOptions.value.length} 个库，请选择默认库和 Dataset 来源库`)
    }
  } finally {
    discovering.value = false
  }
}

function removeDatasetTag(tag: string) {
  form.allowedDatasets = form.allowedDatasets.filter((t) => t !== tag)
}

async function load() {
  if (!session.currentWorkspaceId) {
    list.value = []
    return
  }
  loading.value = true
  try {
    const { data } = await consoleApi.get(`/v1/workspaces/${session.currentWorkspaceId}/datasources`)
    list.value = data.data || []
    if (selectedId.value) {
      const still = list.value.find((d) => d.id === selectedId.value)
      if (still) selectDatasource(still)
    } else if (list.value.length > 0 && mode.value === 'create' && !form.code) {
      selectDatasource(list.value[0])
    }
  } finally {
    loading.value = false
  }
}

async function submitForm() {
  if (newDatasetInput.value.trim()) addDatasetTag()
  if (!form.code.trim() || !form.name.trim() || !form.allowedDatasets.length) {
    ElMessage.warning('请填写编码、名称，并至少添加一个 Dataset 白名单')
    return
  }
  if (mode.value === 'create' && !form.password) {
    ElMessage.warning('创建数据源时必须输入只读账号密码')
    return
  }
  if (mode.value === 'edit' && selectedDatasource.value) {
    const oldAllowed = parseJsonSafe<string[]>(selectedDatasource.value.allowedDatasets, [])
    const removed = oldAllowed.filter((item) => !form.allowedDatasets.includes(item))
    if (removed.length) {
      await ElMessageBox.confirm(
        `将移除 ${removed.join('、')}。保存后相关缓存立即失效，越白名单请求会被拒绝。`,
        '确认收紧数据范围',
        { type: 'warning', confirmButtonText: '确认收紧并保存', cancelButtonText: '取消' },
      )
    }
  }
  saving.value = true
  try {
    const endpointConfig =
      form.type === 'MYSQL'
        ? { host: form.host, port: form.port, database: form.database }
        : { nodes: form.esNodes.split(',').map((s) => s.trim()).filter(Boolean), scheme: 'http' }

    const budgetConfig = {
      clusterMaxConcurrent: form.clusterMaxConcurrent,
      connectTimeoutMs: 5000,
      queryTimeoutMs: 10000,
    }

    if (mode.value === 'create') {
      const { data } = await consoleApi.post('/v1/datasources', {
        workspaceId: form.workspaceId,
        code: form.code,
        name: form.name,
        type: form.type,
        endpointConfig,
        username: form.username,
        password: form.password,
        allowedDatasets: form.allowedDatasets,
        budgetConfig,
      })
      ElMessage.success('数据源已创建并同步至数据面')
      dirty.value = false
      await load()
      if (data.data?.id) {
        const created = list.value.find((d) => d.id === data.data.id)
        if (created) selectDatasource(created)
      }
    } else if (selectedId.value) {
      await consoleApi.put(`/v1/datasources/${selectedId.value}`, {
        name: form.name,
        endpointConfig,
        username: form.username || undefined,
        password: form.password || undefined,
        allowedDatasets: form.allowedDatasets,
        budgetConfig,
      })
      ElMessage.success('数据源配置已保存并热同步')
      dirty.value = false
      await load()
    }
  } finally {
    saving.value = false
  }
}

async function syncMetadata() {
  if (!selectedDatasource.value) return
  syncing.value = true
  try {
    const { data } = await consoleApi.post(`/v1/datasources/${selectedDatasource.value.id}/sync-metadata`)
    const report = data.data
    if (report.driftedDatasets?.length) {
      ElMessage.warning(`同步完成（${report.syncedDatasets} 个数据集），发现 Schema 漂移：${report.driftedDatasets.join(', ')}`)
    } else {
      ElMessage.success(`同步完成（${report.syncedDatasets} 个数据集），未发现 Schema 漂移`)
    }
    await load()
    await loadDatasets(selectedDatasource.value.id)
  } finally {
    syncing.value = false
  }
}

async function toggleStatus() {
  if (!selectedDatasource.value) return
  const target = selectedDatasource.value.status === 'ENABLED' ? 'DISABLED' : 'ENABLED'
  await ElMessageBox.confirm(
    target === 'DISABLED' ? '停用后，该数据源的所有线上查询都会被拒绝。确定继续吗？' : '确定启用该数据源吗？',
    target === 'DISABLED' ? '停用数据源' : '启用数据源',
    { type: 'warning' },
  )
  await consoleApi.post(`/v1/datasources/${selectedDatasource.value.id}/status/${target}`)
  ElMessage.success(target === 'ENABLED' ? '数据源已启用' : '数据源已停用')
  await load()
}

watch(() => session.currentWorkspaceId, async () => {
  selectedId.value = null
  mode.value = 'create'
  dirty.value = false
  await load()
}, { immediate: true })
watch(form, () => {
  if (!restoring.value) dirty.value = true
}, { deep: true })
onBeforeRouteLeave(() => confirmDiscard())
</script>

<template>
  <div class="split-workbench">
    <!-- Left Master List -->
    <el-card shadow="never" class="master-pane">
      <template #header>
        <div class="pane-head">
          <span class="pane-title">数据源目录 ({{ list.length }})</span>
          <el-button type="primary" size="small" :icon="Plus" :disabled="!session.canDevelopCurrentWorkspace" @click="resetToCreate">新建数据源</el-button>
        </div>
      </template>

      <el-input v-model="keyword" placeholder="按名称 / 编码 / 类型筛选" clearable :prefix-icon="Search" style="margin-bottom: 12px" />

      <div v-loading="loading" class="item-list">
        <div
          v-for="ds in filteredList"
          :key="ds.id"
          class="ds-item"
          role="button"
          tabindex="0"
          :class="{ active: mode === 'edit' && selectedId === ds.id }"
          @click="selectDatasource(ds)"
          @keydown.enter="selectDatasource(ds)"
          @keydown.space.prevent="selectDatasource(ds)"
        >
          <div class="ds-item-top">
            <span class="ds-name">{{ ds.name }}</span>
            <el-tag size="small" :type="ds.type === 'MYSQL' ? 'primary' : 'success'">{{ ds.type }}</el-tag>
          </div>
          <div class="ds-item-meta">
            <code>{{ ds.code }}</code>
            <span>Epoch #{{ ds.policyEpoch }}</span>
          </div>
        </div>
        <el-empty v-if="!filteredList.length" description="暂无匹配数据源" :image-size="64" />
      </div>
    </el-card>

    <!-- Right Detail / Editor Panel -->
    <el-card shadow="never" class="detail-pane">
      <template #header>
        <div class="pane-head">
          <div>
            <span class="pane-title">
              {{ mode === 'create' ? '新建数据源' : `编辑数据源 · ${selectedDatasource?.name || ''}` }}
            </span>
            <span v-if="mode === 'edit' && selectedDatasource" class="sub-hint">
              ID #{{ selectedDatasource.id }} · 物理实例 #{{ selectedDatasource.physicalEndpointId }}
            </span>
          </div>
          <div class="pane-actions">
            <el-button v-if="mode === 'edit'" :icon="Refresh" :loading="syncing" :disabled="!session.canDevelopCurrentWorkspace" @click="syncMetadata">
              刷新元数据 / Drift 巡检
            </el-button>
            <el-button v-if="mode === 'edit' && selectedDatasource && session.canManageCurrentWorkspace" @click="toggleStatus">
              {{ selectedDatasource.status === 'ENABLED' ? '停用' : '启用' }}
            </el-button>
            <el-button v-if="session.canDevelopCurrentWorkspace" type="primary" :loading="saving" @click="submitForm">
              {{ mode === 'create' ? '创建并同步' : '保存变更' }}
            </el-button>
          </div>
        </div>
      </template>

      <el-alert
        v-if="mode === 'edit'"
        type="info"
        :closable="false"
        style="margin-bottom: 16px"
        title="数据范围冻结规则：被已发布 API 版本引用后，禁止切库或扩大白名单；允许收紧白名单（自动递增 Policy Epoch 使缓存失效）、轮换凭据与调整并发预算。"
      />

      <el-form :model="form" label-position="top" :disabled="!session.canDevelopCurrentWorkspace">
        <div class="form-grid">
          <el-form-item label="数据源编码">
            <el-input v-model="form.code" :disabled="mode === 'edit'" placeholder="如 order_mysql_ro" />
          </el-form-item>
          <el-form-item label="数据源名称">
            <el-input v-model="form.name" placeholder="如 订单只读库" />
          </el-form-item>
          <el-form-item label="引擎类型">
            <el-radio-group v-model="form.type" :disabled="mode === 'edit'">
              <el-radio-button value="MYSQL">MySQL</el-radio-button>
              <el-radio-button value="ELASTICSEARCH">Elasticsearch</el-radio-button>
            </el-radio-group>
          </el-form-item>
          <el-form-item label="逻辑并发预算（单源上限）">
            <el-input-number v-model="form.clusterMaxConcurrent" :min="1" :max="200" style="width: 100%" />
          </el-form-item>
        </div>

        <el-divider content-position="left">连接与凭据</el-divider>
        <div v-if="form.type === 'MYSQL'" class="form-grid-3">
          <el-form-item label="Host"><el-input v-model="form.host" placeholder="127.0.0.1" /></el-form-item>
          <el-form-item label="Port"><el-input-number v-model="form.port" :min="1" :max="65535" style="width: 100%" /></el-form-item>
          <el-form-item label="Database（可加载选择，也可手填）">
            <div class="database-select">
              <el-select
                v-model="form.database"
                filterable
                allow-create
                default-first-option
                placeholder="选择或输入目标库名"
                :loading="discovering"
                @change="onDefaultDatabaseChange"
              >
                <el-option v-for="database in databaseOptions" :key="database" :value="database" :label="database" />
              </el-select>
              <el-button :loading="discovering" @click="discoverMysql">加载库 / 表</el-button>
            </div>
          </el-form-item>
        </div>
        <el-form-item v-else label="Elasticsearch 节点列表（逗号分隔）">
          <el-input v-model="form.esNodes" placeholder="http://127.0.0.1:9200" />
        </el-form-item>

        <div class="form-grid">
          <el-form-item label="只读账号">
            <el-input v-model="form.username" :placeholder="mode === 'edit' ? '留空表示保持原账号' : '如 readonly_user'" />
          </el-form-item>
          <el-form-item label="密码（AES-256-GCM 密文存储）">
            <el-input
              v-model="form.password"
              type="password"
              show-password
              :placeholder="mode === 'edit' ? '留空表示保持原密码不变' : '请输入密码'"
            />
          </el-form-item>
        </div>

        <el-divider content-position="left">允许访问的数据集白名单（allowed_datasets）</el-divider>
        <div class="tag-editor">
          <div v-if="form.type === 'MYSQL' && databaseOptions.length" class="metadata-source-row">
            <span>Dataset 来源库</span>
            <el-select
              v-model="discoveryDatabase"
              filterable
              placeholder="选择要检索的 Database"
              :loading="discovering"
              @change="discoverMysql"
            >
              <el-option v-for="database in databaseOptions" :key="database" :value="database" :label="database" />
            </el-select>
            <el-button :loading="discovering" @click="discoverMysql">加载该库表</el-button>
          </div>
          <template v-if="datasets.length">
            <div class="metadata-filter-row">
              <el-input
                v-model="datasetPattern"
                clearable
                :prefix-icon="Search"
                placeholder="正则筛选 Dataset，如 ^order_.*_(2024|2025)$"
              />
              <el-button :disabled="!filteredDatasets.length" @click="addAllMatchingDatasets">
                添加全部匹配（{{ filteredDatasets.length }}）
              </el-button>
            </div>
            <div v-if="datasetNameFilter.error" class="regex-error">{{ datasetNameFilter.error }}</div>
            <div class="tag-input-row">
              <el-select
                v-model="selectedDatasetsToAdd"
                multiple
                filterable
                collapse-tags
                collapse-tags-tooltip
                placeholder="多选需要加入白名单的 Dataset"
                style="width: 100%"
              >
                <el-option
                  v-for="dataset in filteredDatasets"
                  :key="dataset.datasetName"
                  :value="dataset.datasetName"
                  :label="`${dataset.datasetName} (${dataset.datasetType})`"
                />
              </el-select>
              <el-button type="primary" plain :disabled="!selectedDatasetsToAdd.length" @click="addSelectedDatasets">
                添加所选
              </el-button>
            </div>
          </template>
          <div class="tag-input-row">
            <el-input
              v-model="newDatasetInput"
              placeholder="输入表名或 ES 索引名，回车或点击添加（支持逗号批量粘贴）"
              @keyup.enter="addDatasetTag"
            />
            <el-button type="primary" plain @click="addDatasetTag">添加</el-button>
          </div>
          <div class="whitelist-hint">正则仅选择当前已发现的具体表。默认库表保存为 table；同实例其他库表保存为 schema.table，可用于 TEMPLATE 跨库 JOIN；不会自动授权未来新增表。</div>
          <div class="tag-list">
            <el-tag
              v-for="tag in form.allowedDatasets"
              :key="tag"
              :closable="session.canDevelopCurrentWorkspace"
              size="large"
              @close="removeDatasetTag(tag)"
            >
              {{ tag }}
            </el-tag>
            <span v-if="!form.allowedDatasets.length" class="empty-hint">暂未配置白名单表/索引，请先添加</span>
          </div>
        </div>
      </el-form>
    </el-card>
  </div>
</template>

<style scoped>
.split-workbench {
  display: grid;
  grid-template-columns: 320px minmax(0, 1fr);
  gap: 16px;
  align-items: start;
}
.pane-head { display: flex; justify-content: space-between; align-items: center; gap: 12px; flex-wrap: wrap; }
.pane-actions { display: flex; align-items: center; gap: 8px; flex-wrap: wrap; }
.pane-title { font-weight: 600; font-size: 15px; }
.sub-hint { display: block; margin: 4px 0 0; font-size: 12px; color: var(--el-text-color-secondary); }
.item-list { display: flex; flex-direction: column; gap: 8px; max-height: calc(100vh - 220px); overflow-y: auto; }
.ds-item {
  padding: 12px;
  border: 1px solid #edf0f5;
  border-radius: 8px;
  cursor: pointer;
  transition: all 0.15s;
}
.ds-item:hover { border-color: #91caff; background: #f8fbff; }
.ds-item:focus-visible { outline: 2px solid #1677ff; outline-offset: 2px; }
.ds-item.active { border-color: #1677ff; background: #e6f4ff; }
.ds-item-top { display: flex; justify-content: space-between; align-items: center; gap: 8px; margin-bottom: 6px; }
.ds-name { font-weight: 600; color: var(--el-text-color-primary); }
.ds-item-meta { display: flex; justify-content: space-between; font-size: 12px; color: var(--el-text-color-secondary); }
.form-grid { display: grid; grid-template-columns: repeat(2, minmax(0, 1fr)); gap: 0 16px; }
.form-grid-3 { display: grid; grid-template-columns: 2fr 1fr 2fr; gap: 0 16px; }
.tag-editor { display: flex; flex-direction: column; gap: 10px; }
.database-select { display: flex; gap: 8px; width: 100%; }
.database-select .el-select { flex: 1; min-width: 0; }
.metadata-filter-row { display: flex; gap: 8px; }
.metadata-source-row { display: flex; align-items: center; gap: 10px; }
.metadata-source-row > span { flex: none; font-size: 13px; color: var(--el-text-color-regular); }
.metadata-source-row .el-select { flex: 1; min-width: 0; }
.metadata-filter-row .el-input { flex: 1; min-width: 0; }
.regex-error { color: var(--el-color-danger); font-size: 12px; }
.whitelist-hint { color: var(--el-text-color-secondary); font-size: 12px; line-height: 1.5; }
.tag-input-row { display: flex; gap: 8px; }
.tag-list { display: flex; flex-wrap: wrap; gap: 8px; min-height: 36px; padding: 10px; background: #fafafa; border: 1px dashed #d9d9d9; border-radius: 6px; }
.empty-hint { font-size: 12px; color: var(--el-text-color-secondary); line-height: 32px; }
@media (max-width: 720px) {
  .pane-actions { width: 100%; }
  .pane-actions .el-button { margin-left: 0; }
  .database-select, .metadata-filter-row, .metadata-source-row, .tag-input-row { align-items: stretch; flex-wrap: wrap; }
  .database-select .el-select, .metadata-source-row .el-select, .metadata-filter-row .el-input, .tag-input-row .el-input { flex-basis: 100%; }
  .item-list { max-height: none; }
  .ds-item-meta { align-items: flex-start; gap: 8px; flex-wrap: wrap; }
}
</style>
