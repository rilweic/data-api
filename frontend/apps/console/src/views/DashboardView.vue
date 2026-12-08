<script setup lang="ts">
import type { ObservabilityOverview, PhysicalEndpoint } from '@data-api/shared'
import * as echarts from 'echarts'
import { onBeforeUnmount, onMounted, ref } from 'vue'
import { consoleApi } from '@/api'

const endpoints = ref<PhysicalEndpoint[]>([])
const overview = ref<ObservabilityOverview | null>(null)
const loading = ref(false)
const chartEl = ref<HTMLDivElement | null>(null)
let chartInstance: echarts.ECharts | null = null

function renderChart(data: ObservabilityOverview) {
  if (!chartEl.value) return
  if (!chartInstance) {
    chartInstance = echarts.init(chartEl.value)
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
  loading.value = true
  try {
    const [peRes, ovRes] = await Promise.all([
      consoleApi.get('/v1/physical-endpoints'),
      consoleApi.get('/v1/observability/overview'),
    ])
    endpoints.value = peRes.data.data || []
    overview.value = ovRes.data.data
    if (overview.value) renderChart(overview.value)
  } finally {
    loading.value = false
  }
}

onMounted(load)
onBeforeUnmount(() => chartInstance?.dispose())
</script>

<template>
  <div class="page">
    <el-row :gutter="16">
      <el-col :span="4">
        <el-card shadow="never">
          <div class="kpi-label">近 30 分钟请求</div>
          <div class="kpi-value">{{ overview?.totalRequests30m ?? 0 }}</div>
        </el-card>
      </el-col>
      <el-col :span="4">
        <el-card shadow="never">
          <div class="kpi-label">429 限流拦截</div>
          <div class="kpi-value warn">{{ overview?.totalRateLimited30m ?? 0 }}</div>
        </el-card>
      </el-col>
      <el-col :span="4">
        <el-card shadow="never">
          <div class="kpi-label">熔断 / 超时</div>
          <div class="kpi-value danger">{{ overview?.totalCircuitOrTimeout30m ?? 0 }}</div>
        </el-card>
      </el-col>
      <el-col :span="4">
        <el-card shadow="never">
          <div class="kpi-label">已发布 API 版本</div>
          <div class="kpi-value primary">{{ overview?.publishedVersionCount ?? 0 }}</div>
        </el-card>
      </el-col>
      <el-col :span="4">
        <el-card shadow="never">
          <div class="kpi-label">待审批订阅</div>
          <div class="kpi-value">{{ overview?.pendingSubscriptions ?? 0 }}</div>
        </el-card>
      </el-col>
      <el-col :span="4">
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
          <span>数据面实时流量与耗时趋势（近 30 分钟 · Redis 分钟级聚合）</span>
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
      </el-table>
    </el-card>
  </div>
</template>

<style scoped>
.card-bar { display: flex; justify-content: space-between; align-items: center; }
.kpi-label { font-size: 13px; color: var(--el-text-color-secondary); margin-bottom: 6px; }
.kpi-value { font-size: 24px; font-weight: 600; color: var(--el-text-color-primary); }
.kpi-value.primary { color: #1677ff; }
.kpi-value.warn { color: #faad14; }
.kpi-value.danger { color: #ff4d4f; }
</style>
