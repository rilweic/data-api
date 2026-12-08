<script setup lang="ts">
import type { CircuitBreakerPolicyItem, RateLimitPolicyItem, SubscriptionItem } from '@data-api/shared'
import { ElMessage } from 'element-plus'
import { onMounted, reactive, ref } from 'vue'
import { consoleApi } from '@/api'

const activeTab = ref('subscriptions')
const subscriptions = ref<SubscriptionItem[]>([])
const rateLimits = ref<RateLimitPolicyItem[]>([])
const circuitBreakers = ref<CircuitBreakerPolicyItem[]>([])

const approveDialog = ref(false)
const currentSub = ref<SubscriptionItem | null>(null)
const approveForm = reactive({
  approvedQps: 20,
  approvedDailyQuota: 10000,
  approvedMonthlyQuota: 300000,
  quotaMode: 'SOFT' as 'SOFT' | 'HARD',
  comment: '同意开通版本访问权限',
})

const rlDialog = ref(false)
const rlForm = reactive({
  workspaceId: 1,
  targetType: 'DATA_API' as RateLimitPolicyItem['targetType'],
  targetId: 1,
  qpsLimit: 50,
  burstCapacity: 80,
  enabled: true,
})

const cbDialog = ref(false)
const cbForm = reactive({
  workspaceId: 1,
  targetType: 'DATA_API' as 'DATASOURCE' | 'DATA_API',
  targetId: 1,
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

async function loadAll() {
  const [sRes, rlRes, cbRes] = await Promise.all([
    consoleApi.get('/v1/subscriptions'),
    consoleApi.get('/v1/governance/rate-limits'),
    consoleApi.get('/v1/governance/circuit-breakers'),
  ])
  subscriptions.value = sRes.data.data || []
  rateLimits.value = rlRes.data.data || []
  circuitBreakers.value = cbRes.data.data || []
}

function openApprove(sub: SubscriptionItem) {
  currentSub.value = sub
  approveForm.approvedQps = sub.requestedQps || 20
  approveForm.approvedDailyQuota = sub.requestedDailyQuota || 10000
  approveDialog.value = true
}

async function submitApprove() {
  if (!currentSub.value) return
  await consoleApi.post(`/v1/subscriptions/${currentSub.value.id}/approve`, approveForm)
  ElMessage.success('版本订阅已审批通过并热同步至数据面')
  approveDialog.value = false
  await loadAll()
}

async function revokeSub(sub: SubscriptionItem) {
  await consoleApi.post(`/v1/subscriptions/${sub.id}/revoke`)
  ElMessage.warning('订阅已吊销')
  await loadAll()
}

async function submitRateLimit() {
  await consoleApi.put('/v1/governance/rate-limits', rlForm)
  ElMessage.success('QPS 限流策略已生效')
  rlDialog.value = false
  await loadAll()
}

async function submitCircuitBreaker() {
  const payload = {
    ...cbForm,
    slowCallRateThreshold: cbForm.targetType === 'DATA_API' ? cbForm.slowCallRateThreshold : null,
    slowCallDurationMs: cbForm.targetType === 'DATA_API' ? cbForm.slowCallDurationMs : null,
  }
  await consoleApi.put('/v1/governance/circuit-breakers', payload)
  ElMessage.success('熔断策略已生效')
  cbDialog.value = false
  await loadAll()
}

onMounted(loadAll)
</script>

<template>
  <el-card shadow="never">
    <el-tabs v-model="activeTab">
      <el-tab-pane label="版本订阅审批（Subscription）" name="subscriptions">
        <el-table :data="subscriptions" empty-text="暂无版本订阅记录">
          <el-table-column prop="id" label="ID" width="70" />
          <el-table-column prop="appId" label="应用 ID" width="90" />
          <el-table-column prop="apiVersionId" label="API 版本 ID" width="110" />
          <el-table-column prop="versionTag" label="版本" width="80" />
          <el-table-column prop="quotaMode" label="配额模式" width="100">
            <template #default="{ row }">
              <el-tag :type="row.quotaMode === 'HARD' ? 'danger' : 'info'">{{ row.quotaMode }}</el-tag>
            </template>
          </el-table-column>
          <el-table-column prop="approvedQps" label="核定 QPS" width="100" />
          <el-table-column prop="approvedDailyQuota" label="日配额" width="110" />
          <el-table-column prop="approvedMonthlyQuota" label="月配额" width="120" />
          <el-table-column prop="status" label="状态" width="110">
            <template #default="{ row }">
              <el-tag :type="row.status === 'APPROVED' ? 'success' : row.status === 'PENDING' ? 'warning' : 'danger'">
                {{ row.status }}
              </el-tag>
            </template>
          </el-table-column>
          <el-table-column label="操作" width="160">
            <template #default="{ row }">
              <el-button v-if="row.status === 'PENDING'" link type="primary" @click="openApprove(row)">审批通过</el-button>
              <el-button v-if="row.status === 'APPROVED'" link type="danger" @click="revokeSub(row)">吊销</el-button>
            </template>
          </el-table-column>
        </el-table>
      </el-tab-pane>

      <el-tab-pane label="五层 QPS 限流策略（Rate Limit）" name="ratelimits">
        <div class="tab-bar">
          <span class="hint">仅管理瞬时 QPS 令牌桶；日/月配额统一由 Subscription 唯一权威管理。</span>
          <el-button type="primary" @click="rlDialog = true">配置 QPS 限流</el-button>
        </div>
        <el-table :data="rateLimits" empty-text="暂无限流规则">
          <el-table-column prop="targetType" label="限流层级" width="180" />
          <el-table-column prop="targetId" label="目标对象 ID" width="120" />
          <el-table-column prop="qpsLimit" label="QPS 速率" width="120" />
          <el-table-column prop="burstCapacity" label="突发桶容量" width="120" />
          <el-table-column prop="enabled" label="状态" width="100">
            <template #default="{ row }">
              <el-tag :type="row.enabled === 1 ? 'success' : 'info'">{{ row.enabled === 1 ? '启用' : '停用' }}</el-tag>
            </template>
          </el-table-column>
        </el-table>
      </el-tab-pane>

      <el-tab-pane label="正交两级熔断策略（Circuit Breaker）" name="circuitbreakers">
        <div class="tab-bar">
          <span class="hint">ADR-0007：DATASOURCE 级仅隔离底层连通性故障（禁用慢调用）；DATA_API 级统计单接口错误与慢调用。</span>
          <el-button type="primary" @click="cbDialog = true">配置熔断策略</el-button>
        </div>
        <el-table :data="circuitBreakers" empty-text="暂无熔断规则">
          <el-table-column prop="targetType" label="熔断层级" width="140">
            <template #default="{ row }">
              <el-tag :type="row.targetType === 'DATASOURCE' ? 'danger' : 'warning'">{{ row.targetType }}</el-tag>
            </template>
          </el-table-column>
          <el-table-column prop="targetId" label="目标 ID" width="100" />
          <el-table-column prop="failureRateThreshold" label="错误率阈值(%)" width="130" />
          <el-table-column prop="slowCallRateThreshold" label="慢调用率(%)" width="120">
            <template #default="{ row }">{{ row.targetType === 'DATASOURCE' ? '禁用' : (row.slowCallRateThreshold ?? '-') }}</template>
          </el-table-column>
          <el-table-column prop="slowCallDurationMs" label="慢调用阈值(ms)" width="130">
            <template #default="{ row }">{{ row.targetType === 'DATASOURCE' ? '禁用' : (row.slowCallDurationMs ?? '-') }}</template>
          </el-table-column>
          <el-table-column prop="fallbackType" label="降级策略" width="130" />
          <el-table-column prop="waitDurationInOpenMs" label="冷却期(ms)" width="120" />
        </el-table>
      </el-tab-pane>
    </el-tabs>
  </el-card>

  <el-dialog v-model="approveDialog" title="审批版本级订阅" width="500px">
    <el-form :model="approveForm" label-width="110px">
      <el-form-item label="核定 QPS"><el-input-number v-model="approveForm.approvedQps" :min="1" /></el-form-item>
      <el-form-item label="日配额上限"><el-input-number v-model="approveForm.approvedDailyQuota" :min="1" :step="1000" /></el-form-item>
      <el-form-item label="月配额上限"><el-input-number v-model="approveForm.approvedMonthlyQuota" :min="1" :step="10000" /></el-form-item>
      <el-form-item label="配额刚性">
        <el-radio-group v-model="approveForm.quotaMode">
          <el-radio-button value="SOFT">SOFT（故障近似放行）</el-radio-button>
          <el-radio-button value="HARD">HARD（故障强拒 503）</el-radio-button>
        </el-radio-group>
      </el-form-item>
      <el-form-item label="审批意见"><el-input v-model="approveForm.comment" /></el-form-item>
    </el-form>
    <template #footer>
      <el-button @click="approveDialog = false">取消</el-button>
      <el-button type="primary" @click="submitApprove">确认审批</el-button>
    </template>
  </el-dialog>

  <el-dialog v-model="rlDialog" title="配置五层 QPS 限流" width="480px">
    <el-form :model="rlForm" label-width="110px">
      <el-form-item label="限流层级">
        <el-select v-model="rlForm.targetType" style="width: 100%">
          <el-option value="PHYSICAL_ENDPOINT" label="PHYSICAL_ENDPOINT（物理实例）" />
          <el-option value="DATASOURCE" label="DATASOURCE（数据源）" />
          <el-option value="DATA_API" label="DATA_API（接口全局）" />
          <el-option value="CONSUMER_APP" label="CONSUMER_APP（应用总限流）" />
          <el-option value="SUBSCRIPTION" label="SUBSCRIPTION（订阅专属）" />
        </el-select>
      </el-form-item>
      <el-form-item label="目标 ID"><el-input-number v-model="rlForm.targetId" :min="1" /></el-form-item>
      <el-form-item label="QPS 速率"><el-input-number v-model="rlForm.qpsLimit" :min="1" /></el-form-item>
      <el-form-item label="突发桶容量"><el-input-number v-model="rlForm.burstCapacity" :min="1" /></el-form-item>
    </el-form>
    <template #footer>
      <el-button @click="rlDialog = false">取消</el-button>
      <el-button type="primary" @click="submitRateLimit">保存生效</el-button>
    </template>
  </el-dialog>

  <el-dialog v-model="cbDialog" title="配置正交两级熔断策略" width="540px">
    <el-form :model="cbForm" label-width="130px">
      <el-form-item label="熔断层级">
        <el-radio-group v-model="cbForm.targetType">
          <el-radio-button value="DATA_API">DATA_API（单接口）</el-radio-button>
          <el-radio-button value="DATASOURCE">DATASOURCE（基础设施）</el-radio-button>
        </el-radio-group>
      </el-form-item>
      <el-form-item label="目标 ID"><el-input-number v-model="cbForm.targetId" :min="1" /></el-form-item>
      <el-form-item label="错误率阈值 (%)"><el-input-number v-model="cbForm.failureRateThreshold" :min="1" :max="100" /></el-form-item>
      <template v-if="cbForm.targetType === 'DATA_API'">
        <el-form-item label="慢调用率 (%)"><el-input-number v-model="cbForm.slowCallRateThreshold" :min="1" :max="100" /></el-form-item>
        <el-form-item label="慢调用阈值 (ms)"><el-input-number v-model="cbForm.slowCallDurationMs" :min="100" :step="500" /></el-form-item>
      </template>
      <el-form-item label="冷却期 (ms)"><el-input-number v-model="cbForm.waitDurationInOpenMs" :min="1000" :step="5000" /></el-form-item>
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
    </el-form>
    <template #footer>
      <el-button @click="cbDialog = false">取消</el-button>
      <el-button type="primary" @click="submitCircuitBreaker">保存生效</el-button>
    </template>
  </el-dialog>
</template>

<style scoped>
.tab-bar { display: flex; justify-content: space-between; align-items: center; margin-bottom: 12px; }
.hint { font-size: 13px; color: var(--el-text-color-secondary); }
</style>
