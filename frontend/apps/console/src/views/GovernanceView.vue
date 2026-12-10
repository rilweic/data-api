<script setup lang="ts">
import type {
  CircuitBreakerPolicyItem,
  ConsumerAppItem,
  DataApiItem,
  DatasourceItem,
  RateLimitPolicyItem,
  SubscriptionItem,
} from '@data-api/shared'
import { Plus } from '@element-plus/icons-vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { computed, reactive, ref, watch } from 'vue'
import { consoleApi } from '@/api'
import { useSessionStore } from '@/stores/session'

const session = useSessionStore()
const activeTab = ref('subscriptions')
const saving = ref(false)
const subStatusFilter = ref<'ALL' | 'PENDING' | 'APPROVED' | 'REVOKED' | 'REJECTED'>('ALL')
const subscriptions = ref<SubscriptionItem[]>([])
const rateLimits = ref<RateLimitPolicyItem[]>([])
const circuitBreakers = ref<CircuitBreakerPolicyItem[]>([])
const datasources = ref<DatasourceItem[]>([])
const apis = ref<DataApiItem[]>([])
const apps = ref<ConsumerAppItem[]>([])
const endpoints = ref<{ id: number; name: string; fingerprint: string }[]>([])

const currentSub = ref<SubscriptionItem | null>(null)
const approveForm = reactive({
  approvedQps: 20,
  approvedDailyQuota: 10000,
  approvedMonthlyQuota: 300000,
  unlimitedQps: false,
  unlimitedDailyQuota: false,
  unlimitedMonthlyQuota: false,
  quotaMode: 'SOFT' as 'SOFT' | 'HARD',
  comment: '同意开通版本访问权限',
})

const rlForm = reactive({
  workspaceId: 1,
  targetType: 'DATA_API' as RateLimitPolicyItem['targetType'],
  targetId: 1,
  qpsLimit: 50,
  burstCapacity: 80,
  enabled: true,
})

const cbForm = reactive({
  workspaceId: 1,
  targetType: 'DATA_API' as 'DATASOURCE' | 'DATA_API',
  targetId: 1,
  slidingWindowType: 'COUNT_BASED',
  slidingWindowSize: 20,
  minimumNumberOfCalls: 10,
  failureRateThreshold: 50,
  slowCallRateThreshold: 60,
  slowCallDurationMs: 2000,
  waitDurationInOpenMs: 30000,
  permittedCallsInHalfOpen: 5,
  fallbackType: 'FAIL_FAST' as 'FAIL_FAST' | 'STATIC_JSON' | 'STALE_CACHE',
  fallbackPayload: '[]',
  enabled: true,
})

const filteredSubs = computed(() => {
  if (subStatusFilter.value === 'ALL') return subscriptions.value
  return subscriptions.value.filter((s) => s.status === subStatusFilter.value)
})

function appLabel(id: number) {
  const app = apps.value.find((item) => item.id === id)
  return app ? `${app.name} (${app.appCode})` : `App #${id}`
}

function apiLabel(id: number) {
  const api = apis.value.find((item) => item.id === id)
  return api ? `${api.name} (${api.apiPath})` : `API #${id}`
}

const rlTargetOptions = computed(() => {
  if (rlForm.targetType === 'PHYSICAL_ENDPOINT') {
    return endpoints.value.map((endpoint) => ({ id: endpoint.id, label: `#${endpoint.id} ${endpoint.fingerprint}` }))
  }
  if (rlForm.targetType === 'CONSUMER_APP') {
    return apps.value.map((app) => ({ id: app.id, label: `#${app.id} ${app.name} (${app.appCode})` }))
  }
  if (rlForm.targetType === 'DATASOURCE') {
    return datasources.value.map((d) => ({ id: d.id, label: `#${d.id} ${d.name} (${d.code})` }))
  }
  if (rlForm.targetType === 'DATA_API') {
    return apis.value.map((a) => ({ id: a.id, label: `#${a.id} ${a.name} (${a.apiPath})` }))
  }
  if (rlForm.targetType === 'SUBSCRIPTION') {
    return subscriptions.value.map((s) => ({ id: s.id, label: `#${s.id} App:${s.appId} / Ver:${s.apiVersionId} (${s.versionTag})` }))
  }
  return []
})

const cbTargetOptions = computed(() => {
  if (cbForm.targetType === 'DATASOURCE') {
    return datasources.value.map((d) => ({ id: d.id, label: `#${d.id} ${d.name} (${d.code})` }))
  }
  return apis.value.map((a) => ({ id: a.id, label: `#${a.id} ${a.name} (${a.apiPath})` }))
})

async function loadAll() {
  if (!session.currentWorkspaceId) return
  rlForm.workspaceId = session.currentWorkspaceId
  cbForm.workspaceId = session.currentWorkspaceId
  const workspaceParams = { workspaceId: session.currentWorkspaceId }
  const [sRes, rlRes, cbRes, dsRes, apiRes, appRes, endpointRes] = await Promise.all([
    consoleApi.get('/v1/subscriptions', { params: workspaceParams }),
    consoleApi.get('/v1/governance/rate-limits', { params: workspaceParams }),
    consoleApi.get('/v1/governance/circuit-breakers', { params: workspaceParams }),
    consoleApi.get(`/v1/workspaces/${session.currentWorkspaceId}/datasources`),
    consoleApi.get(`/v1/workspaces/${session.currentWorkspaceId}/apis`),
    consoleApi.get('/v1/consumer-apps', { params: workspaceParams }),
    consoleApi.get('/v1/physical-endpoints', { params: workspaceParams }),
  ])
  subscriptions.value = sRes.data.data || []
  rateLimits.value = rlRes.data.data || []
  circuitBreakers.value = cbRes.data.data || []
  datasources.value = dsRes.data.data || []
  apis.value = apiRes.data.data || []
  apps.value = appRes.data.data || []
  endpoints.value = endpointRes.data.data || []

  if (currentSub.value) {
    const refreshed = subscriptions.value.find((s) => s.id === currentSub.value?.id)
    if (refreshed) selectSubscription(refreshed)
  } else if (subscriptions.value.length > 0) {
    const firstPending = subscriptions.value.find((s) => s.status === 'PENDING') || subscriptions.value[0]
    selectSubscription(firstPending)
  }
}

/**
 * Resets ALL approval fields including unlimited checkboxes whenever switching subscription rows!
 */
function selectSubscription(sub: SubscriptionItem) {
  currentSub.value = sub
  const isApproved = sub.status === 'APPROVED'
  approveForm.unlimitedQps = isApproved && sub.approvedQps == null
  approveForm.unlimitedDailyQuota = isApproved && sub.approvedDailyQuota == null
  approveForm.unlimitedMonthlyQuota = isApproved && sub.approvedMonthlyQuota == null
  approveForm.approvedQps = sub.approvedQps || sub.requestedQps || 20
  approveForm.approvedDailyQuota = sub.approvedDailyQuota || sub.requestedDailyQuota || 10000
  approveForm.approvedMonthlyQuota = sub.approvedMonthlyQuota || Math.max(approveForm.approvedDailyQuota * 30, 300000)
  approveForm.quotaMode = sub.quotaMode || 'SOFT'
  approveForm.comment = sub.approvalComment || '同意开通版本访问权限'
}

function applyRequestedValues() {
  if (!currentSub.value) return
  approveForm.unlimitedQps = false
  approveForm.unlimitedDailyQuota = false
  approveForm.unlimitedMonthlyQuota = false
  approveForm.approvedQps = currentSub.value.requestedQps || 20
  approveForm.approvedDailyQuota = currentSub.value.requestedDailyQuota || 10000
  approveForm.approvedMonthlyQuota = Math.max(approveForm.approvedDailyQuota * 30, 100000)
}

async function submitApprove() {
  if (!currentSub.value) return
  saving.value = true
  try {
    await consoleApi.post(`/v1/subscriptions/${currentSub.value.id}/approve`, approveForm)
    ElMessage.success(`订阅 #${currentSub.value.id} 已核定生效并热同步至数据面`)
    await loadAll()
  } finally {
    saving.value = false
  }
}

async function rejectSub(sub: SubscriptionItem) {
  const { value } = await ElMessageBox.prompt('请填写拒绝原因，申请人会在 Portal 看到。', '拒绝订阅', {
    confirmButtonText: '确认拒绝', cancelButtonText: '取消', inputPlaceholder: '拒绝原因',
    inputValidator: (value) => Boolean(value?.trim()) || '必须填写拒绝原因',
  })
  await consoleApi.post(`/v1/subscriptions/${sub.id}/reject`, null, { params: { comment: value } })
  ElMessage.success('订阅已拒绝')
  await loadAll()
}

async function revokeSub(sub: SubscriptionItem) {
  const { value } = await ElMessageBox.prompt('吊销后调用会立即被拒绝。请填写吊销原因。', '吊销订阅', {
    type: 'warning', confirmButtonText: '确认吊销', cancelButtonText: '取消',
    inputValidator: (value) => Boolean(value?.trim()) || '必须填写吊销原因',
  })
  await consoleApi.post(`/v1/subscriptions/${sub.id}/revoke`, null, { params: { comment: value } })
  ElMessage.warning(`订阅 #${sub.id} 已吊销`)
  await loadAll()
}

function editRateLimit(row: RateLimitPolicyItem) {
  rlForm.targetType = row.targetType
  rlForm.targetId = row.targetId
  rlForm.qpsLimit = row.qpsLimit
  rlForm.burstCapacity = row.burstCapacity
  rlForm.enabled = row.enabled === 1
}

function resetRateLimit() {
  rlForm.targetType = 'DATA_API'
  rlForm.targetId = apis.value[0]?.id || 1
  rlForm.qpsLimit = 50
  rlForm.burstCapacity = 80
  rlForm.enabled = true
}

async function submitRateLimit() {
  saving.value = true
  try {
    await consoleApi.put('/v1/governance/rate-limits', rlForm)
    ElMessage.success('QPS 限流策略已生效并热同步')
    await loadAll()
  } finally {
    saving.value = false
  }
}

function editCircuitBreaker(row: CircuitBreakerPolicyItem) {
  cbForm.targetType = row.targetType
  cbForm.targetId = row.targetId
  cbForm.slidingWindowType = row.slidingWindowType
  cbForm.slidingWindowSize = row.slidingWindowSize
  cbForm.minimumNumberOfCalls = row.minimumNumberOfCalls
  cbForm.permittedCallsInHalfOpen = row.permittedCallsInHalfOpen
  cbForm.failureRateThreshold = Number(row.failureRateThreshold ?? 50)
  cbForm.slowCallRateThreshold = Number(row.slowCallRateThreshold ?? 60)
  cbForm.slowCallDurationMs = row.slowCallDurationMs ?? 2000
  cbForm.waitDurationInOpenMs = row.waitDurationInOpenMs ?? 30000
  cbForm.fallbackType = row.fallbackType || 'FAIL_FAST'
  cbForm.fallbackPayload = row.fallbackPayload || '[]'
  cbForm.enabled = row.enabled === 1
}

function resetCircuitBreaker() {
  cbForm.targetType = 'DATA_API'
  cbForm.targetId = apis.value[0]?.id || 1
  cbForm.slidingWindowType = 'COUNT_BASED'
  cbForm.slidingWindowSize = 20
  cbForm.minimumNumberOfCalls = 10
  cbForm.permittedCallsInHalfOpen = 5
  cbForm.failureRateThreshold = 50
  cbForm.slowCallRateThreshold = 60
  cbForm.slowCallDurationMs = 2000
  cbForm.waitDurationInOpenMs = 30000
  cbForm.fallbackType = 'FAIL_FAST'
  cbForm.fallbackPayload = '[]'
  cbForm.enabled = true
}

async function submitCircuitBreaker() {
  if (cbForm.fallbackType === 'STATIC_JSON') {
    try {
      JSON.parse(cbForm.fallbackPayload)
    } catch {
      ElMessage.warning('静态兜底内容必须是合法 JSON')
      return
    }
  }
  const payload = {
    ...cbForm,
    slowCallRateThreshold: cbForm.targetType === 'DATA_API' ? cbForm.slowCallRateThreshold : null,
    slowCallDurationMs: cbForm.targetType === 'DATA_API' ? cbForm.slowCallDurationMs : null,
  }
  saving.value = true
  try {
    await consoleApi.put('/v1/governance/circuit-breakers', payload)
    ElMessage.success(cbForm.enabled ? '熔断策略已生效' : '熔断策略已显式禁用（不再回退默认阈值或兜底）')
    await loadAll()
  } finally {
    saving.value = false
  }
}

watch(() => session.currentWorkspaceId, loadAll, { immediate: true })
watch(() => rlForm.targetType, () => {
  rlForm.targetId = rlTargetOptions.value[0]?.id || 1
})
watch(() => cbForm.targetType, () => {
  cbForm.targetId = cbTargetOptions.value[0]?.id || 1
})
</script>

<template>
  <el-card shadow="never">
    <el-tabs v-model="activeTab">
      <!-- Tab 1: Split Subscription Approval Workbench -->
      <el-tab-pane label="版本订阅审批（Subscription）" name="subscriptions">
        <div class="tab-bar">
          <el-radio-group v-model="subStatusFilter" size="small">
            <el-radio-button value="ALL">全部 ({{ subscriptions.length }})</el-radio-button>
            <el-radio-button value="PENDING">待审批 ({{ subscriptions.filter((s) => s.status === 'PENDING').length }})</el-radio-button>
            <el-radio-button value="APPROVED">已生效</el-radio-button>
            <el-radio-button value="REVOKED">已吊销</el-radio-button>
            <el-radio-button value="REJECTED">已拒绝</el-radio-button>
          </el-radio-group>
          <span class="hint">点击左侧任意订阅记录，在右侧直接核定配额或吊销，无需反复开关弹窗</span>
        </div>

        <div class="split-panel">
          <el-table
            :data="filteredSubs"
            highlight-current-row
            class="clickable"
            @row-click="selectSubscription"
            empty-text="暂无版本订阅记录"
          >
            <el-table-column prop="id" label="ID" width="66" />
            <el-table-column label="应用" min-width="170">
              <template #default="{ row }">{{ appLabel(row.appId) }}</template>
            </el-table-column>
            <el-table-column label="Data API" min-width="170">
              <template #default="{ row }">{{ apiLabel(row.apiId) }}</template>
            </el-table-column>
            <el-table-column prop="versionTag" label="Tag" width="66" />
            <el-table-column prop="approvedQps" label="核定QPS" width="90">
              <template #default="{ row }">
                <el-tag v-if="row.status === 'APPROVED' && row.approvedQps == null" size="small" type="info">不限</el-tag>
                <span v-else>{{ row.approvedQps ?? '-' }}</span>
              </template>
            </el-table-column>
            <el-table-column prop="approvedDailyQuota" label="日配额" width="96">
              <template #default="{ row }">
                <el-tag v-if="row.status === 'APPROVED' && row.approvedDailyQuota == null" size="small" type="info">不限</el-tag>
                <span v-else>{{ row.approvedDailyQuota ?? '-' }}</span>
              </template>
            </el-table-column>
            <el-table-column prop="status" label="状态" width="100">
              <template #default="{ row }">
                <el-tag size="small" :type="row.status === 'APPROVED' ? 'success' : row.status === 'PENDING' ? 'warning' : 'danger'">
                  {{ row.status }}
                </el-tag>
              </template>
            </el-table-column>
            <el-table-column label="操作" width="80" fixed="right">
              <template #default="{ row }"><el-button link type="primary" @click.stop="selectSubscription(row)">{{ row.status === 'PENDING' ? '审批' : '查看' }}</el-button></template>
            </el-table-column>
          </el-table>

          <div class="side-editor">
            <template v-if="currentSub">
              <div class="editor-head">
                <span>订阅 #{{ currentSub.id }} 审批与配额核定</span>
                <el-button size="small" plain @click="applyRequestedValues">套用申请值</el-button>
              </div>
              <el-descriptions :column="1" size="small" border style="margin-bottom: 14px">
                <el-descriptions-item label="申请应用">{{ appLabel(currentSub.appId) }}</el-descriptions-item>
                <el-descriptions-item label="API 版本">{{ apiLabel(currentSub.apiId) }} · {{ currentSub.versionTag }}</el-descriptions-item>
                <el-descriptions-item label="申请 QPS">{{ currentSub.requestedQps ?? '未填' }}</el-descriptions-item>
                <el-descriptions-item label="申请日配额">{{ currentSub.requestedDailyQuota ?? '未填' }}</el-descriptions-item>
                <el-descriptions-item label="申请理由">{{ currentSub.applyReason || '无' }}</el-descriptions-item>
              </el-descriptions>

              <el-form :model="approveForm" label-position="top" size="default" :disabled="!session.canManageCurrentWorkspace">
                <el-form-item label="核定 QPS">
                  <div class="quota-row">
                    <el-input-number v-model="approveForm.approvedQps" :min="1" :disabled="approveForm.unlimitedQps" />
                    <el-checkbox v-model="approveForm.unlimitedQps">不限 QPS</el-checkbox>
                  </div>
                </el-form-item>
                <el-form-item label="日配额上限">
                  <div class="quota-row">
                    <el-input-number v-model="approveForm.approvedDailyQuota" :min="1" :step="1000" :disabled="approveForm.unlimitedDailyQuota" />
                    <el-checkbox v-model="approveForm.unlimitedDailyQuota">不限日配额</el-checkbox>
                  </div>
                </el-form-item>
                <el-form-item label="月配额上限">
                  <div class="quota-row">
                    <el-input-number v-model="approveForm.approvedMonthlyQuota" :min="1" :step="10000" :disabled="approveForm.unlimitedMonthlyQuota" />
                    <el-checkbox v-model="approveForm.unlimitedMonthlyQuota">不限月配额</el-checkbox>
                  </div>
                </el-form-item>
                <el-form-item label="配额刚性">
                  <el-radio-group v-model="approveForm.quotaMode">
                    <el-radio-button value="SOFT">SOFT（故障近似放行）</el-radio-button>
                    <el-radio-button value="HARD">HARD（故障强拒 503）</el-radio-button>
                  </el-radio-group>
                </el-form-item>
                <el-form-item label="审批意见"><el-input v-model="approveForm.comment" /></el-form-item>
                <div style="display: flex; gap: 8px; justify-content: flex-end">
                  <el-button v-if="currentSub.status === 'APPROVED'" type="danger" plain @click="revokeSub(currentSub)">
                    吊销订阅
                  </el-button>
                  <el-button v-if="currentSub.status === 'PENDING'" type="danger" plain @click="rejectSub(currentSub)">
                    拒绝申请
                  </el-button>
                  <el-button type="primary" :loading="saving" @click="submitApprove">
                    {{ currentSub.status === 'PENDING' ? '审批通过并生效' : currentSub.status === 'APPROVED' ? '更新核定额度' : '重新审批开通' }}
                  </el-button>
                </div>
              </el-form>
            </template>
            <el-empty v-else description="请选择左侧订阅记录进行审批" :image-size="64" />
          </div>
        </div>
      </el-tab-pane>

      <!-- Tab 2: Split 5-Tier QPS Rate Limit Configurator -->
      <el-tab-pane label="五层 QPS 限流策略（Rate Limit）" name="ratelimits">
        <div class="tab-bar">
          <span class="hint">仅管理瞬时 QPS 令牌桶；点击左侧策略可直接载入右侧编辑，支持按真实资源下拉选择。</span>
          <el-button size="small" plain :icon="Plus" @click="resetRateLimit">新建限流规则</el-button>
        </div>

        <div class="split-panel">
          <el-table :data="rateLimits" class="clickable" @row-click="editRateLimit" empty-text="暂无限流规则">
            <el-table-column prop="targetType" label="限流层级" width="170" />
            <el-table-column prop="targetId" label="目标 ID" width="90" />
            <el-table-column prop="qpsLimit" label="QPS 速率" width="100" />
            <el-table-column prop="burstCapacity" label="突发桶容量" width="105" />
            <el-table-column prop="enabled" label="状态" width="90">
              <template #default="{ row }">
                <el-tag size="small" :type="row.enabled === 1 ? 'success' : 'info'">{{ row.enabled === 1 ? '启用' : '停用' }}</el-tag>
              </template>
            </el-table-column>
            <el-table-column label="操作" width="80" fixed="right">
              <template #default="{ row }"><el-button link type="primary" @click.stop="editRateLimit(row)">编辑</el-button></template>
            </el-table-column>
          </el-table>

          <div class="side-editor">
            <div class="editor-head"><span>配置五层 QPS 限流</span></div>
            <el-form :model="rlForm" label-position="top" :disabled="!session.canManageCurrentWorkspace">
              <el-form-item label="限流层级">
                <el-select v-model="rlForm.targetType" style="width: 100%">
                  <el-option value="PHYSICAL_ENDPOINT" label="PHYSICAL_ENDPOINT（物理实例 · 超管）" />
                  <el-option value="DATASOURCE" label="DATASOURCE（数据源）" />
                  <el-option value="DATA_API" label="DATA_API（接口全局）" />
                  <el-option value="CONSUMER_APP" label="CONSUMER_APP（应用总限流 · 超管）" />
                  <el-option value="SUBSCRIPTION" label="SUBSCRIPTION（订阅专属）" />
                </el-select>
              </el-form-item>
              <el-form-item label="目标资源">
                <el-select v-if="rlTargetOptions.length" v-model="rlForm.targetId" filterable style="width: 100%">
                  <el-option v-for="opt in rlTargetOptions" :key="opt.id" :value="opt.id" :label="opt.label" />
                </el-select>
                <el-input-number v-else v-model="rlForm.targetId" :min="1" style="width: 100%" />
              </el-form-item>
              <div class="two-col">
                <el-form-item label="QPS 速率"><el-input-number v-model="rlForm.qpsLimit" :min="1" style="width: 100%" /></el-form-item>
                <el-form-item label="突发桶容量"><el-input-number v-model="rlForm.burstCapacity" :min="1" style="width: 100%" /></el-form-item>
              </div>
              <el-form-item label="策略开关">
                <el-switch v-model="rlForm.enabled" active-text="启用限流" inactive-text="停用" />
              </el-form-item>
              <div style="display: flex; justify-content: flex-end">
                <el-button type="primary" :loading="saving" @click="submitRateLimit">保存并热同步</el-button>
              </div>
            </el-form>
          </div>
        </div>
      </el-tab-pane>

      <!-- Tab 3: Split Orthogonal Circuit Breaker Configurator -->
      <el-tab-pane label="正交两级熔断策略（Circuit Breaker）" name="circuitbreakers">
        <div class="tab-bar">
          <span class="hint">ADR-0007：DATASOURCE 级仅隔离连通性故障；DATA_API 级统计单接口错误与慢调用；停用后不再回退默认熔断或静态兜底。</span>
          <el-button size="small" plain :icon="Plus" @click="resetCircuitBreaker">新建熔断规则</el-button>
        </div>

        <div class="split-panel">
          <el-table :data="circuitBreakers" class="clickable" @row-click="editCircuitBreaker" empty-text="暂无熔断规则">
            <el-table-column prop="targetType" label="层级" width="125">
              <template #default="{ row }">
                <el-tag size="small" :type="row.targetType === 'DATASOURCE' ? 'danger' : 'warning'">{{ row.targetType }}</el-tag>
              </template>
            </el-table-column>
            <el-table-column prop="targetId" label="目标ID" width="76" />
            <el-table-column prop="failureRateThreshold" label="错误率%" width="86" />
            <el-table-column prop="slowCallDurationMs" label="慢调用" width="90">
              <template #default="{ row }">{{ row.targetType === 'DATASOURCE' ? '禁用' : (row.slowCallDurationMs ? `${row.slowCallDurationMs}ms` : '-') }}</template>
            </el-table-column>
            <el-table-column prop="fallbackType" label="降级策略" width="115" />
            <el-table-column prop="enabled" label="状态" width="80">
              <template #default="{ row }">
                <el-tag size="small" :type="row.enabled === 1 ? 'success' : 'info'">{{ row.enabled === 1 ? '启用' : '禁用' }}</el-tag>
              </template>
            </el-table-column>
            <el-table-column label="操作" width="80" fixed="right">
              <template #default="{ row }"><el-button link type="primary" @click.stop="editCircuitBreaker(row)">编辑</el-button></template>
            </el-table-column>
          </el-table>

          <div class="side-editor">
            <div class="editor-head"><span>配置正交两级熔断策略</span></div>
            <el-form :model="cbForm" label-position="top" :disabled="!session.canManageCurrentWorkspace">
              <el-form-item label="熔断层级">
                <el-radio-group v-model="cbForm.targetType">
                  <el-radio-button value="DATA_API">DATA_API（单接口）</el-radio-button>
                  <el-radio-button value="DATASOURCE">DATASOURCE（底层连通性）</el-radio-button>
                </el-radio-group>
              </el-form-item>
              <el-form-item label="目标资源">
                <el-select v-if="cbTargetOptions.length" v-model="cbForm.targetId" filterable style="width: 100%">
                  <el-option v-for="opt in cbTargetOptions" :key="opt.id" :value="opt.id" :label="opt.label" />
                </el-select>
                <el-input-number v-else v-model="cbForm.targetId" :min="1" style="width: 100%" />
              </el-form-item>
              <div class="two-col">
                <el-form-item label="滑动窗口大小"><el-input-number v-model="cbForm.slidingWindowSize" :min="2" style="width: 100%" /></el-form-item>
                <el-form-item label="最小统计调用数"><el-input-number v-model="cbForm.minimumNumberOfCalls" :min="1" style="width: 100%" /></el-form-item>
              </div>
              <div class="two-col">
                <el-form-item label="错误率阈值 (%)"><el-input-number v-model="cbForm.failureRateThreshold" :min="1" :max="100" style="width: 100%" /></el-form-item>
                <el-form-item label="冷却期 (ms)"><el-input-number v-model="cbForm.waitDurationInOpenMs" :min="1000" :step="5000" style="width: 100%" /></el-form-item>
              </div>
              <div v-if="cbForm.targetType === 'DATA_API'" class="two-col">
                <el-form-item label="慢调用率 (%)"><el-input-number v-model="cbForm.slowCallRateThreshold" :min="1" :max="100" style="width: 100%" /></el-form-item>
                <el-form-item label="慢调用阈值 (ms)"><el-input-number v-model="cbForm.slowCallDurationMs" :min="100" :step="500" style="width: 100%" /></el-form-item>
              </div>
              <el-form-item label="半开状态探测调用数">
                <el-input-number v-model="cbForm.permittedCallsInHalfOpen" :min="1" style="width: 100%" />
              </el-form-item>
              <el-form-item label="降级策略">
                <el-select v-model="cbForm.fallbackType" style="width: 100%">
                  <el-option value="FAIL_FAST" label="FAIL_FAST（返回 503）" />
                  <el-option value="STATIC_JSON" label="STATIC_JSON（返回静态兜底 JSON）" />
                  <el-option value="STALE_CACHE" label="STALE_CACHE（返回陈旧缓存副本）" />
                </el-select>
              </el-form-item>
              <el-form-item v-if="cbForm.fallbackType === 'STATIC_JSON'" label="兜底 JSON">
                <el-input v-model="cbForm.fallbackPayload" type="textarea" :rows="3" />
              </el-form-item>
              <el-form-item label="策略状态">
                <el-switch v-model="cbForm.enabled" active-text="启用熔断" inactive-text="显式禁用（跳过熔断与降级）" />
              </el-form-item>
              <div style="display: flex; justify-content: flex-end">
                <el-button type="primary" :loading="saving" @click="submitCircuitBreaker">保存并热同步</el-button>
              </div>
            </el-form>
          </div>
        </div>
      </el-tab-pane>
    </el-tabs>
  </el-card>
</template>

<style scoped>
.tab-bar { display: flex; justify-content: space-between; align-items: center; gap: 12px; margin-bottom: 14px; flex-wrap: wrap; }
.hint { font-size: 13px; color: var(--el-text-color-secondary); }
.split-panel { display: grid; grid-template-columns: minmax(0, 1.2fr) 420px; gap: 16px; align-items: start; }
.side-editor {
  padding: 16px;
  background: #fafcff;
  border: 1px solid #e6effa;
  border-radius: 8px;
}
.editor-head { display: flex; justify-content: space-between; align-items: center; font-weight: 600; margin-bottom: 14px; font-size: 14px; }
.quota-row { display: flex; align-items: center; gap: 12px; flex-wrap: wrap; }
.two-col { display: grid; grid-template-columns: 1fr 1fr; gap: 0 12px; }
.clickable :deep(tbody tr) { cursor: pointer; }
@media (max-width: 720px) {
  .tab-bar { align-items: flex-start; }
  .side-editor { padding: 12px; }
  .editor-head { align-items: flex-start; gap: 8px; flex-wrap: wrap; }
}
</style>
