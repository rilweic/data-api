<script setup lang="ts">
import type { ObservabilityOverview, PhysicalEndpoint } from '@data-api/shared'
import * as echarts from 'echarts/core'
import { BarChart, LineChart } from 'echarts/charts'
import { GridComponent, LegendComponent, TooltipComponent } from 'echarts/components'
import { CanvasRenderer } from 'echarts/renderers'
import { ElMessage, ElMessageBox } from 'element-plus'
import { onBeforeUnmount, reactive, ref, watch } from 'vue'
import { consoleApi } from '@/api'
import { useSessionStore } from '@/stores/session'

const session = useSessionStore()
const endpoints = ref<PhysicalEndpoint[]>([])
const overview = ref<ObservabilityOverview | null>(null)
const loading = ref(false)
const chartEl = ref<HTMLDivElement | null>(null)
echarts.use([BarChart, LineChart, GridComponent, LegendComponent, TooltipComponent, CanvasRenderer])
let chartInstance: echarts.ECharts | null = null
let chartResizeObserver: ResizeObserver | null = null
const editingEndpoint = ref<PhysicalEndpoint | null>(null)
const endpointForm = reactive({
  maxClusterConcurrent: 40, maxClusterQps: 500, dryRunMaxConcurrent: 4,
  maxQueryExecutionMs: 30000, status: 'ENABLED',
})

function editEndpoint(endpoint: PhysicalEndpoint) {
  editingEndpoint.value = endpoint
  Object.assign(endpointForm, {
    maxClusterConcurrent: endpoint.maxClusterConcurrent,
    maxClusterQps: endpoint.maxClusterQps,
    dryRunMaxConcurrent: endpoint.dryRunMaxConcurrent,
    maxQueryExecutionMs: endpoint.maxQueryExecutionMs,
    status: endpoint.status,
  })
}

async function saveEndpoint() {
  if (!editingEndpoint.value) return
  if (endpointForm.status === 'DISABLED') {
    await ElMessageBox.confirm('停用后新查询会被拒绝，确定继续吗？', '停用 Physical Endpoint', { type: 'warning' })
  }
  await consoleApi.put(`/v1/physical-endpoints/${editingEndpoint.value.id}`, endpointForm)
  ElMessage.success('Physical Endpoint 保护参数已保存')
  editingEndpoint.value = null
  await load()
}

function renderChart(data: ObservabilityOverview) {
  if (!chartEl.value) return
  if (!chartInstance) {
    chartInstance = echarts.init(chartEl.value)
    chartResizeObserver = new ResizeObserver(() => chartInstance?.resize())
    chartResizeObserver.observe(chartEl.value)
  }
  chartInstance.setOption({
    tooltip: { trigger: 'axis' },
    legend: { data: ['总请求数', '成功', '429 限流', '熔断/超时', '平均耗时(ms)'], bottom: 0 },
    grid: { left: 48, right: 56, top: 20, bottom: 44 },
    xAxis: { type: 'category', data: data.series.map((s) => s.time) },
    yAxis: [
      { type: 'value', name: '请求数' },
      { type: 'value', name: '耗时(ms)' },
    ],
    series: [
      { name: '总请求数', type: 'line', smooth: true, color: '#1677ff', data: data.series.map((s) => s.total) },
      { name: '成功', type: 'line', smooth: true, color: '#52c41a', data: data.series.map((s) => s.success) },
      { name: '429 限流', type: 'bar', stack: 'err', color: '#faad14', data: data.series.map((s) => s.rateLimited) },
      { name: '熔断/超时', type: 'bar', stack: 'err', color: '#ff4d4f', data: data.series.map((s) => s.circuitOrTimeout) },
      { name: '平均耗时(ms)', type: 'line', yAxisIndex: 1, smooth: true, color: '#722ed1', data: data.series.map((s) => s.avgLatencyMs) },
    ],
  })
}

async function load() {
  if (!session.currentWorkspaceId) return
  loading.value = true
  try {
    const [peRes, ovRes] = await Promise.all([
      consoleApi.get('/v1/physical-endpoints', { params: { workspaceId: session.currentWorkspaceId } }),
      consoleApi.get('/v1/observability/overview', { params: { workspaceId: session.currentWorkspaceId } }),
    ])
    endpoints.value = peRes.data.data || []
    overview.value = ovRes.data.data
    if (overview.value) renderChart(overview.value)
  } finally {
    loading.value = false
  }
}

const refreshTimer = window.setInterval(load, 60000)
watch(() => session.currentWorkspaceId, load, { immediate: true })
onBeforeUnmount(() => {
  window.clearInterval(refreshTimer)
  chartResizeObserver?.disconnect()
  chartInstance?.dispose()
})
</script>

<template>
  <div class="page">
    <el-row :gutter="16">
      <el-col :xs="12" :sm="8" :lg="4">
        <el-card shadow="never">
          <div class="kpi-label">近 30 分钟请求</div>
          <div class="kpi-value">{{ overview?.totalRequests30m ?? 0 }}</div>
        </el-card>
      </el-col>
      <el-col :xs="12" :sm="8" :lg="4">
        <el-card shadow="never">
          <div class="kpi-label">429 限流拦截</div>
          <div class="kpi-value warn">{{ overview?.totalRateLimited30m ?? 0 }}</div>
        </el-card>
      </el-col>
      <el-col :xs="12" :sm="8" :lg="4">
        <el-card shadow="never">
          <div class="kpi-label">熔断 / 超时</div>
          <div class="kpi-value danger">{{ overview?.totalCircuitOrTimeout30m ?? 0 }}</div>
        </el-card>
      </el-col>
      <el-col :xs="12" :sm="8" :lg="4">
        <el-card shadow="never">
          <div class="kpi-label">已发布 API 版本</div>
          <div class="kpi-value primary">{{ overview?.publishedVersionCount ?? 0 }}</div>
        </el-card>
      </el-col>
      <el-col :xs="12" :sm="8" :lg="4">
        <el-card shadow="never">
          <div class="kpi-label">待审批订阅</div>
          <div class="kpi-value">{{ overview?.pendingSubscriptions ?? 0 }}</div>
        </el-card>
      </el-col>
      <el-col :xs="12" :sm="8" :lg="4">
        <el-card shadow="never">
          <div class="kpi-label">Schema 漂移告警</div>
          <div class="kpi-value" :class="{ danger: (overview?.driftedApis ?? 0) > 0 }">
            {{ overview?.driftedApis ?? 0 }}
          </div>
        </el-card>
      </el-col>
    </el-row>

    <el-card shadow="never" style="margin-top: 16px">
      <template #header>
        <div class="card-bar">
          <span>流量与耗时趋势 <span class="card-subtitle">近 30 分钟 · Redis 分钟级聚合</span></span>
          <el-button link type="primary" @click="load">刷新</el-button>
        </div>
      </template>
      <div ref="chartEl" style="height: 280px; width: 100%" />
    </el-card>

    <el-card shadow="never" style="margin-top: 16px">
      <template #header>物理存储实例保护天花板（Physical Endpoints）</template>
      <el-table :data="endpoints" v-loading="loading" empty-text="暂无已纳管的物理存储实例">
        <el-table-column prop="fingerprint" label="物理指纹" min-width="220" />
        <el-table-column prop="type" label="引擎类型" width="140">
          <template #default="{ row }">
            <el-tag :type="row.type === 'MYSQL' ? 'primary' : 'success'">{{ row.type }}</el-tag>
          </template>
        </el-table-column>
        <el-table-column prop="maxClusterConcurrent" label="集群硬并发上限" width="140" />
        <el-table-column prop="maxClusterQps" label="集群 QPS 天花板" width="140" />
        <el-table-column prop="dryRunMaxConcurrent" label="Dry-Run 子上限" width="140" />
        <el-table-column prop="maxQueryExecutionMs" label="源端执行上限 (ms)" width="160" />
        <el-table-column prop="status" label="状态" width="100" />
        <el-table-column v-if="session.isSuperAdmin" label="操作" width="90">
          <template #default="{ row }"><el-button link type="primary" @click="editEndpoint(row)">调整</el-button></template>
        </el-table-column>
      </el-table>
      <el-form v-if="editingEndpoint && session.isSuperAdmin" :model="endpointForm" inline class="endpoint-editor">
        <el-form-item label="硬并发"><el-input-number v-model="endpointForm.maxClusterConcurrent" :min="1" /></el-form-item>
        <el-form-item label="QPS"><el-input-number v-model="endpointForm.maxClusterQps" :min="1" /></el-form-item>
        <el-form-item label="Dry-Run 并发"><el-input-number v-model="endpointForm.dryRunMaxConcurrent" :min="1" /></el-form-item>
        <el-form-item label="源端上限(ms)"><el-input-number v-model="endpointForm.maxQueryExecutionMs" :min="1000" /></el-form-item>
        <el-form-item label="状态"><el-select v-model="endpointForm.status" style="width: 130px"><el-option value="ENABLED" label="启用" /><el-option value="DISABLED" label="停用" /></el-select></el-form-item>
        <el-form-item class="form-actions">
          <el-button type="primary" @click="saveEndpoint">保存</el-button>
          <el-button @click="editingEndpoint = null">取消</el-button>
        </el-form-item>
      </el-form>
    </el-card>
  </div>
</template>

<style scoped>
.card-bar { display: flex; justify-content: space-between; align-items: center; gap: 12px; }
.card-subtitle { display: block; margin-top: 2px; font-size: 12px; font-weight: 400; color: var(--el-text-color-secondary); }
.kpi-label { font-size: 13px; color: var(--el-text-color-secondary); margin-bottom: 6px; }
.kpi-value { font-size: 28px; line-height: 1.25; font-weight: 600; color: var(--el-text-color-primary); font-variant-numeric: tabular-nums; }
:deep(.el-row) { row-gap: 16px; }
:deep(.el-col) { margin-bottom: 0; }
.kpi-value.primary { color: #1677ff; }
.kpi-value.warn { color: #d48806; }
.kpi-value.danger { color: #ff4d4f; }
.endpoint-editor { margin-top: 16px; padding: 16px 16px 0; background: #fafcff; border: 1px solid #e6effa; border-radius: 8px; }
.endpoint-editor .form-actions { margin-left: auto; }
@media (max-width: 600px) {
  .card-bar { align-items: flex-start; }
  .endpoint-editor .form-actions { margin-left: 0; }
}
</style>
