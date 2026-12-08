export interface ApiResponse<T> {
  code: string
  message: string
  requestId: string
  data: T
  page?: {
    mode: string
    page?: number
    pageSize: number
    total?: number
    hasMore?: boolean
    nextCursor?: string
  }
}

export interface Workspace {
  id: number
  code: string
  name: string
  description?: string
  status: string
}

export interface PhysicalEndpoint {
  id: number
  fingerprint: string
  type: 'MYSQL' | 'ELASTICSEARCH'
  name: string
  maxClusterConcurrent: number
  maxClusterQps: number
  dryRunMaxConcurrent: number
  maxQueryExecutionMs: number
  status: string
}

export interface DatasourceItem {
  id: number
  workspaceId: number
  physicalEndpointId: number
  code: string
  name: string
  type: 'MYSQL' | 'ELASTICSEARCH'
  endpointConfig: string
  username?: string
  allowedDatasets: string
  budgetConfig: string
  policyEpoch: number
  status: string
}

export interface ApiCategoryItem {
  id: number
  name: string
  description?: string
  sortOrder: number
}

export interface CatalogCategoryItem {
  name: string
  description?: string
  count: number
}

export interface DataApiItem {
  id: number
  workspaceId: number
  code: string
  name: string
  description?: string
  category?: string
  httpMethod: 'GET' | 'POST'
  apiPath: string
  accessLevel: 'OPEN' | 'RESTRICTED'
  firstPublishedAt?: string
  driftStatus: string
}

export interface ApiVersionItem {
  id: number
  apiId: number
  datasourceId: number
  versionTag: string
  status: 'DRAFT' | 'PUBLISHED' | 'DEPRECATED' | 'OFFLINE'
  queryMode: 'WIZARD' | 'TEMPLATE'
  datasetName?: string
  referencedDatasets: string
  wizardConfig?: string
  queryTemplate?: string
  paramSchema?: string
  responseSchema?: string
  guardrailConfig?: string
  cacheConfig?: string
  maskingRules?: string
  cacheEpoch: number
  publishedAt?: string
}

export interface DryRunResult {
  rows: Record<string, unknown>[]
  maskingDiagnostics: { field: string; strategy: string; matchedRows: number }[]
  renderedQuery: string
  queryLatencyMs: number
}

export interface ConsumerAppItem {
  id: number
  appCode: string
  name: string
  description?: string
  department?: string
  status: string
}

export interface AppCredentialItem {
  id: number
  appId: number
  appKey: string
  status: 'ACTIVE' | 'ROTATING' | 'REVOKED'
  expiresAt?: string
  createdAt?: string
}

export interface IssuedCredentialView {
  credentialId: number
  appId: number
  appKey: string
  appSecretOnce: string
  status: string
}

export interface SubscriptionItem {
  id: number
  appId: number
  apiId: number
  apiVersionId: number
  versionTag: string
  status: 'PENDING' | 'APPROVED' | 'REJECTED' | 'REVOKED' | 'EXPIRED'
  quotaMode: 'SOFT' | 'HARD'
  applyReason?: string
  requestedQps?: number
  requestedDailyQuota?: number
  approvedQps?: number
  approvedDailyQuota?: number
  approvedMonthlyQuota?: number
  approvalComment?: string
  approvedAt?: string
}

export interface RateLimitPolicyItem {
  id: number
  workspaceId?: number
  targetType: 'PHYSICAL_ENDPOINT' | 'DATASOURCE' | 'DATA_API' | 'CONSUMER_APP' | 'SUBSCRIPTION'
  targetId: number
  qpsLimit: number
  burstCapacity: number
  enabled: number
}

export interface CircuitBreakerPolicyItem {
  id: number
  workspaceId: number
  targetType: 'DATASOURCE' | 'DATA_API'
  targetId: number
  slidingWindowType: string
  slidingWindowSize: number
  minimumNumberOfCalls: number
  failureRateThreshold: number
  slowCallRateThreshold?: number
  slowCallDurationMs?: number
  waitDurationInOpenMs: number
  permittedCallsInHalfOpen: number
  fallbackType: 'FAIL_FAST' | 'STATIC_JSON' | 'STALE_CACHE'
  fallbackPayload?: string
  enabled: number
}

export interface AccessLogItem {
  id: number
  requestId: string
  requestedAt: string
  workspaceCode?: string
  apiId?: number
  apiVersionTag?: string
  appKey?: string
  httpMethod?: string
  requestPath?: string
  httpStatus: number
  errorCode?: string
  governanceOutcome: string
  quotaCharged: number
  totalLatencyMs: number
  queryLatencyMs: number
  rowCount: number
  errorMessage?: string
}

export interface ObservabilityOverview {
  totalRequests30m: number
  totalRateLimited30m: number
  totalCircuitOrTimeout30m: number
  publishedVersionCount: number
  pendingSubscriptions: number
  driftedApis: number
  series: {
    time: string
    total: number
    success: number
    rateLimited: number
    circuitOrTimeout: number
    avgLatencyMs: number
  }[]
}

export interface CatalogItem {
  apiVersionId: number
  apiId: number
  workspaceCode: string
  name: string
  description?: string
  category?: string
  httpMethod: 'GET' | 'POST'
  fullPath: string
  versionTag: string
  status: string
  accessLevel: string
  subscriberCount?: number
  hasMasking?: boolean
  publishedAt?: string
}

export interface ApiDocBundle {
  apiVersionId: number
  fullPath: string
  httpMethod: string
  openApiJson: string
  codeSnippets: { curl: string; python: string; java: string }
}
