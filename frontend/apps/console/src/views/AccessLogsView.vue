<script setup lang="ts">
import type { AccessLogItem } from '@data-api/shared'
import { onMounted, reactive, ref } from 'vue'
import { consoleApi } from '@/api'

const logs = ref<AccessLogItem[]>([])
const loading = ref(false)
const query = reactive({
  requestId: '',
  appKey: '',
  governanceOutcome: '',
  httpStatus: undefined as number | undefined,
})

async function search() {
  loading.value = true
  try {
    const params: Record<string, unknown> = { limit: 100 }
    if (query.requestId) params.requestId = query.requestId
    if (query.appKey) params.appKey = query.appKey
    if (query.governanceOutcome) params.governanceOutcome = query.governanceOutcome
    if (query.httpStatus) params.httpStatus = query.httpStatus
    const { data } = await consoleApi.get('/v1/observability/access-logs', { params })
    logs.value = data.data || []
  } finally {
    loading.value = false
  }
}

onMounted(search)
</script>

<template>
  <el-card shadow="never">
    <template #header>调用日志审计（MySQL 按天分区 access_log）</template>
    <el-form :inline="true" :model="query" style="margin-bottom: 12px">
      <el-form-item label="Request ID"><el-input v-model="query.requestId" placeholder="req_..." clearable /></el-form-item>
      <el-form-item label="AppKey"><el-input v-model="query.appKey" placeholder="ak_..." clearable /></el-form-item>
      <el-form-item label="治理结果">
        <el-select v-model="query.governanceOutcome" clearable placeholder="全部" style="width: 180px">
          <el-option value="PASSED" label="PASSED" />
          <el-option value="CACHE_HIT_L1" label="CACHE_HIT_L1" />
          <el-option value="RATE_LIMITED" label="RATE_LIMITED" />
          <el-option value="QUOTA_EXCEEDED" label="QUOTA_EXCEEDED" />
          <el-option value="FALLBACK_STATIC" label="FALLBACK_STATIC" />
          <el-option value="DATASET_DENIED" label="DATASET_DENIED" />
        </el-select>
      </el-form-item>
      <el-form-item>
        <el-button type="primary" @click="search">查询</el-button>
      </el-form-item>
    </el-form>

    <el-table :data="logs" v-loading="loading" empty-text="暂无调用日志">
      <el-table-column prop="requestedAt" label="时间" width="175" />
      <el-table-column prop="requestId" label="Request ID" min-width="210">
        <template #default="{ row }"><code>{{ row.requestId }}</code></template>
      </el-table-column>
      <el-table-column prop="appKey" label="AppKey" width="140" />
      <el-table-column prop="requestPath" label="请求路径" min-width="200" />
      <el-table-column prop="httpStatus" label="HTTP" width="80">
        <template #default="{ row }">
          <el-tag :type="row.httpStatus < 300 ? 'success' : row.httpStatus === 429 ? 'warning' : 'danger'">
            {{ row.httpStatus }}
          </el-tag>
        </template>
      </el-table-column>
      <el-table-column prop="governanceOutcome" label="治理结果" width="160" />
      <el-table-column prop="quotaCharged" label="扣配额" width="80">
        <template #default="{ row }">{{ row.quotaCharged === 1 ? '是' : '否' }}</template>
      </el-table-column>
      <el-table-column prop="totalLatencyMs" label="耗时(ms)" width="90" />
      <el-table-column prop="rowCount" label="行数" width="75" />
    </el-table>
  </el-card>
</template>
