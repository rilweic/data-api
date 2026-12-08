<script setup lang="ts">
import type { DatasourceItem } from '@data-api/shared'
import { ElMessage } from 'element-plus'
import { onMounted, reactive, ref } from 'vue'
import { consoleApi } from '@/api'

const list = ref<DatasourceItem[]>([])
const loading = ref(false)
const dialogVisible = ref(false)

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
  allowedDatasetsText: '',
  clusterMaxConcurrent: 20,
})

async function load() {
  loading.value = true
  try {
    const { data } = await consoleApi.get('/v1/workspaces/1/datasources')
    list.value = data.data || []
  } finally {
    loading.value = false
  }
}

async function createDatasource() {
  const allowedDatasets = form.allowedDatasetsText
    .split(',')
    .map((s) => s.trim())
    .filter(Boolean)

  const endpointConfig =
    form.type === 'MYSQL'
      ? { host: form.host, port: form.port, database: form.database }
      : { nodes: form.esNodes.split(',').map((s) => s.trim()).filter(Boolean), scheme: 'http' }

  await consoleApi.post('/v1/datasources', {
    workspaceId: form.workspaceId,
    code: form.code,
    name: form.name,
    type: form.type,
    endpointConfig,
    username: form.username,
    password: form.password,
    allowedDatasets,
    budgetConfig: { clusterMaxConcurrent: form.clusterMaxConcurrent, connectTimeoutMs: 5000, queryTimeoutMs: 10000 },
  })
  ElMessage.success('数据源已创建并同步至数据面')
  dialogVisible.value = false
  await load()
}

async function syncMetadata(ds: DatasourceItem) {
  const { data } = await consoleApi.post(`/v1/datasources/${ds.id}/sync-metadata`)
  const report = data.data
  if (report.driftedDatasets?.length) {
    ElMessage.warning(`同步完成（${report.syncedDatasets} 个数据集），发现 Schema 漂移：${report.driftedDatasets.join(', ')}`)
  } else {
    ElMessage.success(`同步完成（${report.syncedDatasets} 个数据集），未发现 Schema 漂移`)
  }
  await load()
}

onMounted(load)
</script>

<template>
  <el-card shadow="never">
    <template #header>
      <div class="card-bar">
        <span>数据源与白名单（Datasource）</span>
        <el-button type="primary" @click="dialogVisible = true">新增数据源</el-button>
      </div>
    </template>

    <el-table :data="list" v-loading="loading" empty-text="暂无数据源">
      <el-table-column prop="code" label="编码" width="160" />
      <el-table-column prop="name" label="名称" min-width="180" />
      <el-table-column prop="type" label="类型" width="140">
        <template #default="{ row }">
          <el-tag :type="row.type === 'MYSQL' ? 'primary' : 'success'">{{ row.type }}</el-tag>
        </template>
      </el-table-column>
      <el-table-column prop="allowedDatasets" label="允许访问的表/索引白名单" min-width="240" />
      <el-table-column prop="policyEpoch" label="策略 Epoch" width="110" />
      <el-table-column prop="status" label="状态" width="100">
        <template #default="{ row }">
          <el-tag type="success">{{ row.status }}</el-tag>
        </template>
      </el-table-column>
      <el-table-column label="操作" width="180">
        <template #default="{ row }">
          <el-button link type="primary" @click="syncMetadata(row)">刷新元数据 / Drift 检测</el-button>
        </template>
      </el-table-column>
    </el-table>
  </el-card>

  <el-dialog v-model="dialogVisible" title="新增数据源" width="560px">
    <el-form :model="form" label-width="120px">
      <el-form-item label="编码"><el-input v-model="form.code" placeholder="如 order_mysql_ro" /></el-form-item>
      <el-form-item label="名称"><el-input v-model="form.name" placeholder="如 订单只读库" /></el-form-item>
      <el-form-item label="类型">
        <el-radio-group v-model="form.type">
          <el-radio-button value="MYSQL">MySQL</el-radio-button>
          <el-radio-button value="ELASTICSEARCH">Elasticsearch</el-radio-button>
        </el-radio-group>
      </el-form-item>
      <template v-if="form.type === 'MYSQL'">
        <el-form-item label="Host"><el-input v-model="form.host" /></el-form-item>
        <el-form-item label="Port"><el-input-number v-model="form.port" :min="1" :max="65535" /></el-form-item>
        <el-form-item label="Database"><el-input v-model="form.database" placeholder="目标库名" /></el-form-item>
      </template>
      <template v-else>
        <el-form-item label="ES 节点列表"><el-input v-model="form.esNodes" placeholder="http://127.0.0.1:9200" /></el-form-item>
      </template>
      <el-form-item label="账号"><el-input v-model="form.username" /></el-form-item>
      <el-form-item label="密码"><el-input v-model="form.password" type="password" show-password /></el-form-item>
      <el-form-item label="白名单表/索引">
        <el-input v-model="form.allowedDatasetsText" placeholder="逗号分隔，如 orders,customers" />
      </el-form-item>
      <el-form-item label="逻辑并发预算"><el-input-number v-model="form.clusterMaxConcurrent" :min="1" :max="200" /></el-form-item>
    </el-form>
    <template #footer>
      <el-button @click="dialogVisible = false">取消</el-button>
      <el-button type="primary" @click="createDatasource">确认创建</el-button>
    </template>
  </el-dialog>
</template>

<style scoped>
.card-bar { display: flex; justify-content: space-between; align-items: center; }
</style>
