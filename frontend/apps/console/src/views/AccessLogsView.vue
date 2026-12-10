<script setup lang="ts">
import type { AccessLogItem, DataApiItem } from '@data-api/shared'
import { ElMessage } from 'element-plus'
import { reactive, ref, watch } from 'vue'
import { consoleApi } from '@/api'
import { useSessionStore } from '@/stores/session'

const session = useSessionStore()
const logs = ref<AccessLogItem[]>([])
const apis = ref<DataApiItem[]>([])
const loading = ref(false)
const total = ref(0)
const page = ref(1)
const pageSize = ref(50)
const detail = ref<AccessLogItem | null>(null)
const timeRange = ref<[string, string] | null>(null)
const query = reactive({
  requestId: '', appKey: '', apiId: undefined as number | undefined,
  governanceOutcome: '', errorCode: '', httpStatus: undefined as number | undefined,
})
const outcomes = [
  'PASSED', 'STALE_LEASE_REJECTED', 'DATASET_DENIED', 'RATE_LIMITED', 'QUOTA_EXCEEDED',
  'DS_CIRCUIT_OPEN', 'API_CIRCUIT_OPEN', 'CONCURRENCY_REJECTED', 'CONCURRENCY_LEASE_UNAVAILABLE',
  'ENDPOINT_DRAINING', 'CACHE_HIT_L1', 'CACHE_HIT_L2', 'FALLBACK_STALE', 'FALLBACK_STATIC',
  'AUTH_REQUIRED', 'AUTH_SIGNATURE_INVALID', 'AUTH_TOKEN_EXPIRED', 'AUTH_CREDENTIAL_REVOKED',
  'AUTH_REPLAY_DETECTED', 'SUBSCRIPTION_VERSION_NOT_GRANTED', 'APP_SUSPENDED', 'QUERY_TIMEOUT', 'INTERNAL_ERROR',
]

async function search(reset = false) {
  if (!session.currentWorkspaceId) return
  if (reset) page.value = 1
  loading.value = true
  try {
    const params: Record<string, unknown> = {
      workspaceId: session.currentWorkspaceId,
      limit: pageSize.value,
      offset: (page.value - 1) * pageSize.value,
    }
    for (const key of ['requestId', 'appKey', 'apiId', 'governanceOutcome', 'errorCode', 'httpStatus'] as const) {
      if (query[key]) params[key] = query[key]
    }
    if (timeRange.value) {
      params.startTime = timeRange.value[0]
      params.endTime = timeRange.value[1]
    }
    const { data } = await consoleApi.get('/v1/observability/access-logs', { params })
    logs.value = data.data || []
    total.value = data.page?.total || 0
  } finally {
    loading.value = false
  }
}

async function loadWorkspace() {
  if (!session.currentWorkspaceId) return
  const { data } = await consoleApi.get(`/v1/workspaces/${session.currentWorkspaceId}/apis`)
  apis.value = data.data || []
  await search(true)
}

async function resetFilters() {
  Object.assign(query, { requestId: '', appKey: '', apiId: undefined, governanceOutcome: '', errorCode: '', httpStatus: undefined })
  timeRange.value = null
  await search(true)
}

async function copyRequestId(id: string) {
  await navigator.clipboard.writeText(id)
  ElMessage.success('Request ID 已复制')
}

watch(() => session.currentWorkspaceId, loadWorkspace, { immediate: true })
watch(pageSize, () => search(true))
</script>

<template>
  <el-card shadow="never">
    <template #header>调用日志审计</template>
    <el-form :inline="true" :model="query" class="filters">
      <el-form-item label="时间范围">
        <el-date-picker v-model="timeRange" class="time-range" type="datetimerange" start-placeholder="开始时间" end-placeholder="结束时间"
          value-format="YYYY-MM-DDTHH:mm:ss" />
      </el-form-item>
      <el-form-item label="Request ID"><el-input v-model="query.requestId" placeholder="req_..." clearable /></el-form-item>
      <el-form-item label="AppKey"><el-input v-model="query.appKey" placeholder="ak_..." clearable /></el-form-item>
      <el-form-item label="Data API">
        <el-select v-model="query.apiId" clearable filterable placeholder="全部" style="width: 210px">
          <el-option v-for="api in apis" :key="api.id" :value="api.id" :label="`${api.name} (${api.apiPath})`" />
        </el-select>
      </el-form-item>
      <el-form-item label="HTTP"><el-input-number v-model="query.httpStatus" :min="100" :max="599" placeholder="全部" /></el-form-item>
      <el-form-item label="错误码"><el-input v-model="query.errorCode" clearable placeholder="QUERY_TIMEOUT" /></el-form-item>
      <el-form-item label="治理结果">
        <el-select v-model="query.governanceOutcome" clearable filterable placeholder="全部" style="width: 250px">
          <el-option v-for="outcome in outcomes" :key="outcome" :value="outcome" :label="outcome" />
        </el-select>
      </el-form-item>
      <el-form-item>
        <el-button type="primary" :loading="loading" @click="search(true)">查询</el-button>
        <el-button @click="resetFilters">重置条件</el-button>
      </el-form-item>
    </el-form>

    <el-table v-loading="loading" :data="logs" empty-text="暂无调用日志" class="clickable" @row-click="(row: AccessLogItem) => detail = row">
      <el-table-column prop="requestedAt" label="时间" width="175" />
      <el-table-column prop="requestId" label="Request ID" min-width="220">
        <template #default="{ row }"><code>{{ row.requestId }}</code></template>
      </el-table-column>
      <el-table-column prop="appKey" label="AppKey" width="140" />
      <el-table-column prop="requestPath" label="请求路径" min-width="200" show-overflow-tooltip />
      <el-table-column prop="httpStatus" label="HTTP" width="80">
        <template #default="{ row }">
          <el-tag :type="row.httpStatus < 300 ? 'success' : row.httpStatus === 429 ? 'warning' : 'danger'">{{ row.httpStatus }}</el-tag>
        </template>
      </el-table-column>
      <el-table-column prop="governanceOutcome" label="治理结果" min-width="180" />
      <el-table-column prop="errorCode" label="错误码" min-width="150" />
      <el-table-column prop="quotaCharged" label="扣配额" width="80">
        <template #default="{ row }">{{ row.quotaCharged === 1 ? '是' : '否' }}</template>
      </el-table-column>
      <el-table-column prop="totalLatencyMs" label="总耗时(ms)" width="100" />
      <el-table-column prop="queryLatencyMs" label="查询(ms)" width="90" />
      <el-table-column prop="rowCount" label="行数" width="75" />
      <el-table-column label="操作" width="80" fixed="right">
        <template #default="{ row }"><el-button link type="primary" @click.stop="detail = row">详情</el-button></template>
      </el-table-column>
    </el-table>
    <el-pagination v-model:current-page="page" v-model:page-size="pageSize" :total="total"
      :page-sizes="[20, 50, 100, 200]" layout="total, sizes, prev, pager, next" @current-change="search()" />

    <el-drawer :model-value="Boolean(detail)" :with-header="false" size="min(520px, 100vw)" @close="detail = null">
      <template v-if="detail">
        <el-descriptions :column="1" border title="调用日志详情">
          <el-descriptions-item label="Request ID">{{ detail.requestId }}</el-descriptions-item>
          <el-descriptions-item label="时间">{{ detail.requestedAt }}</el-descriptions-item>
          <el-descriptions-item label="工作空间">{{ detail.workspaceCode }}</el-descriptions-item>
          <el-descriptions-item label="API 版本">{{ detail.apiVersionTag }}</el-descriptions-item>
          <el-descriptions-item label="请求">{{ detail.httpMethod }} {{ detail.requestPath }}</el-descriptions-item>
          <el-descriptions-item label="HTTP / 错误码">{{ detail.httpStatus }} / {{ detail.errorCode || '-' }}</el-descriptions-item>
          <el-descriptions-item label="治理结果">{{ detail.governanceOutcome }}</el-descriptions-item>
          <el-descriptions-item label="总 / 查询耗时">{{ detail.totalLatencyMs }} / {{ detail.queryLatencyMs }} ms</el-descriptions-item>
          <el-descriptions-item label="错误详情">{{ detail.errorMessage || '无' }}</el-descriptions-item>
        </el-descriptions>
        <el-button type="primary" style="margin-top: 16px" @click="copyRequestId(detail.requestId)">复制 Request ID</el-button>
      </template>
    </el-drawer>
  </el-card>
</template>

<style scoped>
.filters { row-gap: 4px; }
.time-range { width: 340px; }
.clickable :deep(tbody tr) { cursor: pointer; }
@media (max-width: 720px) {
  .filters :deep(.el-form-item), .filters :deep(.el-form-item__content) { width: 100%; margin-right: 0; }
  .filters :deep(.el-input), .filters :deep(.el-select), .filters :deep(.el-input-number), .time-range { width: 100% !important; }
}
</style>
