<script setup lang="ts">
import type { DatasourceItem } from '@data-api/shared'
import { Plus, Refresh, Search } from '@element-plus/icons-vue'
import { ElMessage } from 'element-plus'
import { computed, onMounted, reactive, ref } from 'vue'
import { consoleApi } from '@/api'

const list = ref<DatasourceItem[]>([])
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

function parseJsonSafe<T>(raw: string | undefined, fallback: T): T {
  if (!raw) return fallback
  try {
    return JSON.parse(raw) as T
  } catch {
    return fallback
  }
}

function resetToCreate() {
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
}

function selectDatasource(ds: DatasourceItem) {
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
}

function addDatasetTag() {
  const items = newDatasetInput.value
    .split(/[,，\s]+/)
    .map((s) => s.trim())
    .filter(Boolean)
  for (const item of items) {
    if (!form.allowedDatasets.includes(item)) {
      form.allowedDatasets.push(item)
    }
  }
  newDatasetInput.value = ''
}

function removeDatasetTag(tag: string) {
  form.allowedDatasets = form.allowedDatasets.filter((t) => t !== tag)
}

async function load() {
  loading.value = true
  try {
    const { data } = await consoleApi.get('/v1/workspaces/1/datasources')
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
  } finally {
    syncing.value = false
  }
}

onMounted(load)
</script>

<template>
  <div class="split-workbench">
    <!-- Left Master List -->
    <el-card shadow="never" class="master-pane">
      <template #header>
        <div class="pane-head">
          <span class="pane-title">数据源目录 ({{ list.length }})</span>
          <el-button type="primary" size="small" :icon="Plus" @click="resetToCreate">新建数据源</el-button>
        </div>
      </template>

      <el-input v-model="keyword" placeholder="按名称 / 编码 / 类型筛选" clearable :prefix-icon="Search" style="margin-bottom: 12px" />

      <div v-loading="loading" class="item-list">
        <div
          v-for="ds in filteredList"
          :key="ds.id"
          class="ds-item"
          :class="{ active: mode === 'edit' && selectedId === ds.id }"
          @click="selectDatasource(ds)"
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

    <!-- Right Detail / Editor Panel (Zero Modals!) -->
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
          <div style="display: flex; gap: 8px">
            <el-button v-if="mode === 'edit'" :icon="Refresh" :loading="syncing" @click="syncMetadata">
              刷新元数据 / Drift 巡检
            </el-button>
            <el-button type="primary" :loading="saving" @click="submitForm">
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

      <el-form :model="form" label-position="top">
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
          <el-form-item label="Database"><el-input v-model="form.database" placeholder="目标库名" /></el-form-item>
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
          <div class="tag-input-row">
            <el-input
              v-model="newDatasetInput"
              placeholder="输入表名或 ES 索引名，回车或点击添加（支持逗号批量粘贴）"
              @keyup.enter="addDatasetTag"
            />
            <el-button type="primary" plain @click="addDatasetTag">添加</el-button>
          </div>
          <div class="tag-list">
            <el-tag
              v-for="tag in form.allowedDatasets"
              :key="tag"
              closable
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
.pane-head { display: flex; justify-content: space-between; align-items: center; gap: 12px; }
.pane-title { font-weight: 600; font-size: 15px; }
.sub-hint { margin-left: 10px; font-size: 12px; color: var(--el-text-color-secondary); }
.item-list { display: flex; flex-direction: column; gap: 8px; max-height: calc(100vh - 220px); overflow-y: auto; }
.ds-item {
  padding: 12px;
  border: 1px solid #edf0f5;
  border-radius: 8px;
  cursor: pointer;
  transition: all 0.15s;
}
.ds-item:hover { border-color: #91caff; background: #f8fbff; }
.ds-item.active { border-color: #1677ff; background: #e6f4ff; }
.ds-item-top { display: flex; justify-content: space-between; align-items: center; gap: 8px; margin-bottom: 6px; }
.ds-name { font-weight: 600; color: var(--el-text-color-primary); }
.ds-item-meta { display: flex; justify-content: space-between; font-size: 12px; color: var(--el-text-color-secondary); }
.form-grid { display: grid; grid-template-columns: repeat(2, minmax(0, 1fr)); gap: 0 16px; }
.form-grid-3 { display: grid; grid-template-columns: 2fr 1fr 2fr; gap: 0 16px; }
.tag-editor { display: flex; flex-direction: column; gap: 10px; }
.tag-input-row { display: flex; gap: 8px; }
.tag-list { display: flex; flex-wrap: wrap; gap: 8px; min-height: 36px; padding: 10px; background: #fafafa; border: 1px dashed #d9d9d9; border-radius: 6px; }
.empty-hint { font-size: 12px; color: var(--el-text-color-secondary); line-height: 32px; }
</style>
