# Data API Platform — 系统架构与详细设计

> 本设计文档严格遵循 [CONTEXT.md](../CONTEXT.md) 中的领域词汇表，并落地 [ADR-0001](./adr/0001-split-control-and-data-planes.md) 至 [ADR-0008](./adr/0008-sync-watermark-staleness-lease-and-redis-degradation.md) 的全部架构决策。

---

## 1. 系统总览与架构拓扑

平台采用 **控制面（Control Plane）与数据面（Data Plane）物理拆分** 的企业级架构：
- **控制面（`data-api-control-plane`）**：面向内部研发管理员与外部调用方开发者，负责 `Workspace` 管理、`Physical Endpoint` 全局硬并发天花板、`Datasource` 接入与 `Dataset` 元数据巡检、`Data API` 设计/安全试跑/版本发布、版本级 `Subscription` 审批、治理策略配置及监控日志查询。
- **数据面（`data-api-data-plane`）**：完全无状态、可水平弹性扩展的高并发只读查询网关，负责一致性快照冷启动、快照租约健康检查、`Consumer App` 与 `App Credential` 鉴权、多层分布式 `Rate Limit` 与同槽原子日+月预占/退还 `Quota` 管控、缓存前置白名单校验、正交分工的两级 `Circuit Breaker Policy`、带 Watchdog 续期与源端终止确认的物理并发租约隔离、白名单+AST 级 SQL/ES DSL 安全执行、字段 `Masking Rule` 脱敏及异步指标/审计落盘。

```mermaid
flowchart TB
    subgraph Clients["客户端与调用方"]
        AdminUser["内部研发 / 管理员"]
        PortalUser["业务方开发者"]
        CallerApp["外部 Consumer App (M2M)"]
    end

    subgraph Frontend["统一前端 (pnpm Monorepo · Vue 3 + Element Plus)"]
        Console["apps/console (管理平台 + 开发者门户)"]
    end

    subgraph Backend["Java 17 + Spring Boot 3.4 后端集群"]
        CP["data-api-control-plane (控制面服务)"]
        DP1["data-api-data-plane #1 (数据面无状态节点)"]
        DP2["data-api-data-plane #N (数据面无状态节点)"]
    end

    subgraph PlatformInfra["平台基础设施"]
        MetaDB[("Platform MySQL 8.0\n元数据 + sync_sequence/change_log + Access Log 分区表")]
        Redis[("Redis 7 (支持 Cluster)\nBucket4j / {subId}同槽配额 / 物理并发租约 / L2 缓存 / PubSub")]
        Prom["Prometheus + Grafana"]
    end

    subgraph TargetStores["被纳管的 Physical Endpoint"]
        TargetMySQL[("目标 MySQL 实例\n按物理实例受控 HikariCP 连接池")]
        TargetES[("目标 Elasticsearch 7.x / 8.x\n低层 RestClient 池")]
    end

    AdminUser --> Console
    PortalUser --> Console
    Console --> CP

    CallerApp -->|"HTTPS /api/{workspace}/{version}/{path}"| DP1
    CallerApp -->|"HTTPS /api/{workspace}/{version}/{path}"| DP2

    CP --> MetaDB
    CP -->|"事务提交后 Pub/Sub + Dry-Run 并发槽"| Redis
    Redis -->|"连续水位线热同步 & 活跃副本数"| DP1
    Redis -->|"连续水位线热同步 & 活跃副本数"| DP2

    DP1 -->|"Bucket4j / 并发租约(Watchdog) / L2 缓存"| Redis
    DP2 -->|"Bucket4j / 并发租约(Watchdog) / L2 缓存"| Redis
    DP1 -->|"冷启动一致性快照 + 10s 有序对账 + 批量 Access Log"| MetaDB
    DP2 -->|"冷启动一致性快照 + 10s 有序对账 + 批量 Access Log"| MetaDB
    DP1 -->|"Micrometer Metrics"| Prom
    DP2 -->|"Micrometer Metrics"| Prom

    DP1 --> TargetMySQL
    DP1 --> TargetES
    DP2 --> TargetMySQL
    DP2 --> TargetES
    CP -.->|"元数据探查 & 受控脱敏 Dry-Run"| TargetMySQL
    CP -.->|"元数据探查 & 受控脱敏 Dry-Run"| TargetES
```

### 1.1 开源组件复用选型清单（零重复造轮子）

| 能力域 | 选定开源组件 | 职责说明 |
| :--- | :--- | :--- |
| 运行时与框架 | **Java 17 + Spring Boot 3.4.x + Spring MVC** | 企业级稳定基线，与 JDBC/Resilience4j 无缝契合 |
| 元数据 ORM 与迁移 | **MyBatis-Plus + Flyway** | 平台元数据库 CRUD 与版本化表结构迁移 |
| 动态 SQL 模板引擎 | **MyBatis `XMLLanguageDriver` + `SqlTemplateGuard` 白名单校验** | 仅允许 `<if>` / `<choose>` / `<where>` / `<trim>` / `<foreach>` 等只读标签（不允许 `<sql>` / `<include>`，独立 MyBatis 无法解析）；解析后校验 `test` / `collection` 表达式子集与解码后的文本、属性值，拒绝 `@`、`new`、`<bind>`、`${}` 与非白名单方法调用；发布审计枚举 `<choose>` 全部分支，阻断 OGNL 执行与审计遗漏 |
| SQL 安全审计与表白名单 | **JSqlParser** | AST 级校验单条 `SELECT`、提取全部物理表名核对白名单、允许同一 Physical Endpoint 内精确授权的 `schema.table`、拦截未授权跨库与危险函数、注入安全 `LIMIT` |
| MySQL 连接池 | **HikariCP**（独立池 + 物理实例级并发硬顶约束） | 独立连接/查询超时、平滑重建与延迟回收 |
| ES 接入客户端 | **Elasticsearch Low-Level `RestClient`** | 直接执行原生 JSON DSL、读取 Mapping 与执行 `_tasks` 取消/确认，兼容 ES 7.10+ 与 8.x |
| 分布式限流、配额与并发槽 | **Bucket4j (`bucket4j-redis`) + Redisson** | 原子 Redis+Lua 令牌桶、`{subId}` 同槽原子日+月预占/幂等退还、带 Watchdog 续期分布式并发租约 |
| 熔断、隔离与超时 | **Resilience4j** (`circuitbreaker`, `bulkhead`, `timelimiter`) | 正交分工的两级熔断 + Java 17 线程池隔离与超时取消 |
| 控制面/门户认证授权 | **Sa-Token** | 轻量 RBAC、统一 Console 会话访问门户接口、Workspace 角色与 Consumer App 归属校验、预留 OIDC/LDAP SSO 扩展 |
| 本地快照、L1 缓存与防重放 | **Caffeine** | 数据面零网络开销快照、带 `cacheEpoch` 的短 TTL L1 响应缓存、按条目 `Expiry` 的本地 Nonce 去重 |
| 数据脱敏与工具 | **Hutool (`DesensitizedUtil`) + Jackson** | 手机号/身份证/邮箱/银行卡/正则掩码脱敏 |
| OpenAPI 文档生成 | **swagger-core (`io.swagger.core.v3`)** | 动态构造并导出标准 OpenAPI 3.0.3 JSON 契约 |
| 可观测性 | **Micrometer + Prometheus** | QPS、P95/P99 延迟、限流/熔断/配额退还、同步租约与排空隔离状态指标 |
| 前端技术栈 | **Vue 3 + TypeScript + Vite + Pinia + Element Plus + ECharts** | `pnpm` Workspace 共享基础设施，单站点按身份动态组合管理与门户菜单，Element Plus 与 ECharts 按需引入 |

---

## 2. 仓库与多模块目录结构

```text
data-api/
├── CONTEXT.md                         # 领域通用语言词汇表
├── docs/
│   ├── architecture.md                # 本文档
│   └── adr/                           # 架构决策记录 (0001 ~ 0008)
├── deploy/
│   ├── docker-compose.yml             # 本地开发依赖：MySQL 8.0 / Redis 7 / ES 8 / Prometheus
│   └── sql/                           # 初始化测试样例库脚本
├── backend/                           # Maven 多模块工程 (Java 17 + Spring Boot 3.4)
│   ├── pom.xml                        # 父 POM，统一依赖版本管理
│   ├── data-api-common/               # 响应信封、错误码、AES-256-GCM 加密、HMAC/JWT 工具、Masking 转换器
│   ├── data-api-domain/               # 领域模型、Entity、Mapper、事务序列化变更流水与一致性快照契约
│   ├── data-api-datasource/           # Physical Endpoint 归并、动态连接池、元数据采集、Schema Drift、MySQL/ES 执行与源端取消确认
│   ├── data-api-governance/           # Bucket4j 限流、{subId} 同槽配额 Lua、Watchdog 并发租约与排空隔离、正交熔断、L1/L2 缓存
│   ├── data-api-control-plane/        # 独立部署服务：Sa-Token 认证、Console/Portal API、受控脱敏 Dry-Run、OpenAPI 导出、事务变更发布
│   └── data-api-data-plane/           # 独立部署服务：无状态数据面网关、一致性冷启动、租约探针、连续水位线应用、异步分区 Access Log
└── frontend/                          # pnpm Workspace Monorepo (Vue 3 + TS)
    ├── pnpm-workspace.yaml
    ├── package.json
    ├── packages/
    │   └── shared/                    # 共享类型、Axios 拦截器、Element Plus 按需注册与统一主题
    └── apps/
        └── console/                   # 统一研发管理与开发者自助门户（按身份显示菜单）
```

---

## 3. 核心领域模型与元数据库设计（Platform MySQL 8.0）

### 3.1 领域实体关系图（ER Diagram）

```mermaid
erDiagram
    WORKSPACE ||--o{ WORKSPACE_MEMBER : "has"
    SYS_USER ||--o{ WORKSPACE_MEMBER : "joins"
    PHYSICAL_ENDPOINT ||--o{ DATASOURCE : "backs"
    WORKSPACE ||--o{ DATASOURCE : "owns"
    DATASOURCE ||--o{ DATASET_METADATA : "contains"
    WORKSPACE ||--o{ DATA_API : "owns"
    DATA_API ||--o{ API_VERSION : "versions"
    DATASOURCE ||--o{ API_VERSION : "version-bound source"
    SYS_USER ||--o{ CONSUMER_APP : "manages"
    CONSUMER_APP ||--o{ APP_CREDENTIAL : "holds"
    CONSUMER_APP ||--o{ SUBSCRIPTION : "subscribes"
    API_VERSION ||--o{ SUBSCRIPTION : "version-scoped grant"
    RATE_LIMIT_POLICY }o--|| WORKSPACE : "scoped in"
    CIRCUIT_BREAKER_POLICY }o--|| WORKSPACE : "scoped in"
```

### 3.2 核心数据表设计规范

所有业务表统一包含主键 `id BIGINT`、`created_by`、`created_at`、`updated_at`、`deleted`（审计表与同步序列表除外），由 Flyway (`V1__init_schema.sql`) 管理。

#### 1) 组织与用户（Workspace & RBAC）
- **`sys_user`**：`id`, `username` (UK), `password_hash` (BCrypt), `display_name`, `email`, `sso_provider`, `sso_subject`, `platform_role` (`SUPER_ADMIN` / `USER`), `status` (`ACTIVE` / `DISABLED`)。
- **`workspace`**：`id`, `code` (UK，用于 API 路径前缀如 `crm`), `name`, `description`, `status`。
- **`workspace_member`**：`id`, `workspace_id`, `user_id`, `role` (`WORKSPACE_ADMIN` / `API_DEVELOPER` / `VIEWER`)，唯一索引 `(workspace_id, user_id)`。

#### 2) 物理实例、数据源与数据集（Physical Endpoint, Datasource & Dataset）
- **`physical_endpoint`**（平台级，跨 Workspace 自动归并保护同一物理库）：
  - `id`, `fingerprint` (UK：MySQL 为 `mysql://{canonical_host}:{port}`，ES 为 `es://{cluster_uuid}`), `type` (`MYSQL` / `ELASTICSEARCH`), `name`
  - `max_cluster_concurrent`（**集群级总并发硬上限**，如 `40`；Redis 不可用时绝不突破此上限）, `max_cluster_qps`（总 QPS 天花板）
  - `dry_run_max_concurrent`（控制面 Dry-Run 专属子上限，默认 `min(5, floor(max_cluster_concurrent * 0.1))`）
  - `max_query_execution_ms`（源端可证明硬执行上限，MySQL 对应 `MAX_EXECUTION_TIME` 上界，ES 对应排空上限）
  - `status` (`ENABLED` / `DISABLED`)
- **`datasource`**（Workspace 逻辑数据源）：
  - `id`, `workspace_id`, `physical_endpoint_id` (FK), `code` (同 Workspace 唯一), `name`, `type` (`MYSQL` / `ELASTICSEARCH`)
  - `endpoint_config` (`JSON`：MySQL 的 host/port/**database**/params；ES 的 nodes/scheme/version/namespace)
  - `username`, `secret_ciphertext` (**AES-256-GCM 密文**), `secret_key_version`
  - `allowed_datasets` (`JSON`：**允许查询的物理表/视图/索引白名单**，底层 DB 账号须同时遵循最小权限原则)
  - `budget_config` (`JSON`：`clusterMaxConcurrent` <= 物理天花板、`connectTimeoutMs`、`queryTimeoutMs`)
  - `policy_epoch` (`BIGINT`：每次收紧 `allowed_datasets` 时原子递增，驱动关联缓存即时失效)
  - `status` (`ENABLED` / `DISABLED`), `last_health_check_at`, `last_health_status`
  - > **数据源数据范围冻结约束**：一旦某 `Datasource` 被任意处于 `PUBLISHED`、`DEPRECATED` 或仍可恢复上线的 `OFFLINE` 状态的 `API Version` 引用，**严禁原地修改 `physical_endpoint_id`、目标数据库名（`endpoint_config.database`）或扩大 `allowed_datasets` 白名单**！仅允许原地轮换凭证密码、调整连接池/超时参数，以及**收紧** `allowed_datasets`（收紧时递增 `policy_epoch` 并令 L1/L2/陈旧缓存全部立即失效）。如需切换物理实例、切换库或扩大授权范围，必须创建新的 `Datasource` 并发布新 `API Version` 重新审批订阅。
  - 控制台通过独立短连接发现当前只读账号可见的 MySQL Database 与 Dataset，支持默认库选择、独立 Dataset 来源库、多选和正则筛选；默认库表保存为 `table`，其他库表保存为 `schema.table`。对已保存的 Datasource，发现接口只允许在已存 Host/端口上切换 Schema，连接凭据始终取自库中配置，不接受客户端 JDBC 参数，库名与 Host 做格式校验；发现接口按用户做单节点限流（每分钟 20 次）、限制节点并发连接（4 个）并记录审计日志，元数据采集使用批量 `INFORMATION_SCHEMA` 查询避免按 Schema 的 N+1，前端正则筛选限制长度并拒绝嵌套量词。MySQL TEMPLATE 可在同一 Physical Endpoint 内 JOIN 精确授权的多个 Database，缓存前校验与 Schema Drift 使用同一限定名（大小写不敏感）；未授权跨库、系统 Schema 和跨实例 JOIN 仍禁止。WIZARD 模式仍只支持默认库单表，跨库查询必须使用 TEMPLATE。
- **`dataset_metadata`**：
  - `id`, `datasource_id`, `dataset_name`, `dataset_type` (`TABLE` / `VIEW` / `INDEX` / `ALIAS`)
  - `schema_snapshot` (`JSON`), `schema_hash` (`VARCHAR(64)` SHA-256), `synced_at`

#### 3) 数据接口与不可变版本（Data API & API Version）
- **`data_api`**（稳定路由标识载体）：
  - `id`, `workspace_id`, `code`, `name`, `description`
  - `http_method` (`GET` / `POST`), `api_path`（联合 `(workspace_id, api_path, http_method)` 唯一）
  - `access_level` (`OPEN` 自动审批 / `RESTRICTED` 人工审批)
  - `first_published_at`（首次发布时间戳）
  - `drift_status` (`NORMAL` / `DRIFT_DETECTED`), `drift_detail` (`JSON`)
  - > **路由冻结约束**：`first_published_at != NULL` 后，`workspace_id`、`http_method`、`api_path` 永久冻结。
- **`api_version`**（独立演进与完全不可变的执行契约）：
  - `id`, `api_id`, `version_tag`（如 `v1`, `v2`，联合 `(api_id, version_tag)` 唯一）
  - **`datasource_id` (FK)**（下沉至版本表，切换数据源必须发新版本并重审订阅）
  - `status` (`DRAFT` / `PUBLISHED` / `DEPRECATED` / `OFFLINE`)
  - `query_mode` (`WIZARD` / `TEMPLATE`), `dataset_name`, `referenced_datasets` (`JSON`：发布时通过 AST/DSL 静态解析提取的全部涉及表/索引清单，供缓存前快速权限校验)
  - `wizard_config` (`JSON`), `query_template` (`TEXT`), `param_schema` (`JSON`), `response_schema` (`JSON`)
  - `guardrail_config` (`JSON`：`maxPageSize` 默认 1000、`maxOffset` 默认 10000、`enableCursor`、`queryTimeoutMs`、`strictReplayCheck` 默认 `true`，Redis 故障时 HMAC nonce 校验 fail-closed 返回 503)
  - `cache_config` (`JSON`：`enabled`, `l1Enabled`, `l1TtlSeconds`, `l2TtlSeconds`, `staleTtlSeconds`, `cacheHitCountsQuota` 默认 `true`, `staleCacheCountsQuota` 默认 `false`)
  - `cache_epoch` (`BIGINT`：手动清缓存或版本状态/规则变更时递增)
  - `masking_rules` (`JSON`), `published_at`, `published_by`
  - > **版本不可变约束**：进入 `PUBLISHED` / `DEPRECATED` / `OFFLINE` 后，全部执行契约字段与 `datasource_id` 永久冻结。

#### 4) 调用方与版本级订阅（Consumer App, App Credential & Subscription）
- **`consumer_app`**：`id`, `app_code` (UK), `name`, `description`, `owner_user_id`, `department`, `status` (`ACTIVE` / `SUSPENDED`)。
- **`app_credential`**：
  - `id`, `app_id`, `app_key` (UK), `app_secret_ciphertext` (**AES-256-GCM 密文**), `secret_key_version`
  - `status` (`ACTIVE` / `ROTATING` / `REVOKED`), `expires_at`, `last_used_at`（同 App 至多 2 组并存支持无感轮换）。
- **`subscription`**（**严格绑定到具体 `API Version`，且为日/月 `Quota` 唯一权威数据源**）：
  - `id`, `app_id`, `api_id`, `api_version_id`, `version_tag`（唯一索引 `(app_id, api_version_id)`）
  - `status` (`PENDING` / `APPROVED` / `REJECTED` / `REVOKED` / `EXPIRED`)
  - `quota_mode` (`SOFT` 故障期近似放行默认 / `HARD` 故障期严格拒单 `503`；均定位于访问管控，非正式财务计费)
  - `apply_reason`, `requested_qps`, `requested_daily_quota`, `approved_qps`, `approved_daily_quota`, `approved_monthly_quota`
  - `approver_id`, `approval_comment`, `approved_at`, `expires_at`

#### 5) 流量治理策略（Rate Limit & Circuit Breaker Policy）
- **`rate_limit_policy`**（**仅承载瞬时 QPS 令牌桶配置**）：
  - `id`, `workspace_id`（`PHYSICAL_ENDPOINT` 级为 NULL）, `target_type` (`PHYSICAL_ENDPOINT` / `DATASOURCE` / `DATA_API` / `CONSUMER_APP` / `SUBSCRIPTION`), `target_id`
  - `qps_limit`, `burst_capacity`, `enabled`
- **`circuit_breaker_policy`**：
  - `id`, `workspace_id`, `target_type` (`DATASOURCE` / `DATA_API`), `target_id`
  - `sliding_window_type`, `sliding_window_size`, `minimum_number_of_calls`, `failure_rate_threshold`
  - `slow_call_rate_threshold`, `slow_call_duration_ms`（**仅 `target_type = DATA_API` 有效；`DATASOURCE` 级禁用慢调用熔断**）
  - `wait_duration_in_open_ms`, `permitted_calls_in_half_open`, `fallback_type` (`FAIL_FAST` / `STATIC_JSON` / `STALE_CACHE`), `fallback_payload` (`TEXT`), `enabled`

#### 6) 事务序列化变更流水与分区审计日志
- **`metadata_sync_sequence`**（单行行锁序列表，杜绝 `AUTO_INCREMENT` 事务回滚空洞）：
  - `id TINYINT PRIMARY KEY`（固定行 `id = 1`）, `current_version BIGINT NOT NULL`
- **`metadata_change_log`**（由同事务行锁分配严格连续的 `version`，**禁止使用 `AUTO_INCREMENT`**）：
  - `version BIGINT PRIMARY KEY`, `domain`, `target_id BIGINT`, `operation` (`UPSERT` / `DELETE` / `REVOKE`), `created_at`
- **`access_log`**（MySQL **按天 `RANGE` 分区表**，预建未来 7 天分区，自动 `DROP PARTITION` 清理过期数据）：
  - `id`, `request_id`, `requested_at`（联合主键 `(id, requested_at)`）
  - `workspace_code`, `api_id`, `api_version_id`, `api_version_tag`, `datasource_id`, `physical_endpoint_id`, `app_id`, `cred_id`, `app_key`
  - `client_ip`, `http_method`, `request_path`, `http_status`, `error_code`
  - `governance_outcome` (`PASSED` / `STALE_LEASE_REJECTED` / `DATASET_DENIED` / `RATE_LIMITED` / `QUOTA_EXCEEDED` / `DS_CIRCUIT_OPEN` / `API_CIRCUIT_OPEN` / `CONCURRENCY_REJECTED` / `CONCURRENCY_LEASE_UNAVAILABLE` / `ENDPOINT_DRAINING` / `CACHE_HIT_L1` / `CACHE_HIT_L2` / `FALLBACK_STALE` / `FALLBACK_STATIC`)
  - `quota_charged` (`TINYINT`), `total_latency_ms`, `query_latency_ms`, `row_count`, `error_message`

---

## 4. 数据面请求执行管道设计（Data Plane Pipeline）

数据面节点完全无状态，运行时路由、凭证、版本订阅与策略均驻留本地不可变内存快照，单次请求零元数据库查询。

```mermaid
flowchart LR
    Req["1. 入口 & 快照租约门禁\n分配 requestId\n未Ready或超60s未应用最新快照直接503"] --> Route["2. 路由与版本匹配\nPUBLISHED / DEPRECATED"]
    Route --> Auth["3. M2M 鉴权与版本订阅校验\nJWT(含credId) 或 HMAC(600s Nonce)\n校验 App + Credential + Subscription"]
    Auth --> Valid["4. 入参校验 & 缓存前白名单校验\n类型/分页/排序 + referenced_datasets\n必须全部命中 allowed_datasets"]
    Valid --> RL["5. 五层 QPS 限流 + 同槽日月配额预占\n全层QPS通过后单Lua原子预占\n{subId} 同槽日+月同成同败"]
    RL --> Cache{"6. L1/L2 响应缓存?\nKey含 policyEpoch+cacheEpoch"}
    Cache -->|"CACHE_HIT"| Mask
    Cache -->|"未命中/未开启"| DSCB["7a. 外层 Datasource 熔断器\n仅统计基础设施故障\n禁用慢调用统计"]
    DSCB --> APICB["7b. 中层 Data API 熔断器\n统计查询错/超时与慢调用\n忽略底层基础设施故障与并发满"]
    APICB --> Conc["7c. 物理硬并发租约 + 排空门禁\n排空隔离期拒新查源(503)\nWatchdog续期 + 源端确认终止后释放"]
    Conc --> Engine["8. 运行时 AST/DSL 复核 + 执行\nMySQL: MAX_EXECUTION_TIME+KILL QUERY\nES: X-Opaque-Id+_tasks 取消确认"]
    Engine --> Mask["9. Masking Rule 脱敏\n+ 统一响应信封"]
    DSCB -.->|"OPEN / 降级"| FB["Fallback Policy\n503 / STATIC / STALE(核验epoch)"]
    APICB -.->|"OPEN / 降级"| FB
    Conc -.->|"满 / 无租约 / 排空 / 超时"| FB
    FB --> Refund["10. {subId}同槽幂等配额退还 + 异步落盘\n5xx/STATIC/STALE 自动退还日+月\nMicrometer + 批量 Access Log"]
    Mask --> Refund
```

### 4.1 关键环节生产级细则

#### (1) 快照租约门禁与吊销 SLA
- 数据面入口检查节点已完成冷启动且 `System.currentTimeMillis() - lastAppliedVerifiedAt <= 60_000ms`。
- `lastAppliedVerifiedAt` 仅在完成对 `metadata_change_log` 的查询**并按序将全部已提交变更成功应用至本地内存快照后**才刷新（绝不因单纯 DB 探活续租）。
- 连续超 **60 秒** 未能完成有序应用时，Readiness 探针自动翻红摘流，同时对新请求返回 HTTP `503 SNAPSHOT_LEASE_EXPIRED`。
- **可量化凭证吊销 SLA**：正常 `< 1s + 应用耗时`；漏通知 `<= 10s + 应用耗时`；全断联 `<= 60s` 强制拒单。

#### (2) M2M 双模式鉴权、JWT 凭证吊销与 HMAC 600s Nonce
- **Bearer JWT**：Claims 嵌入 `appId`、`credId`、`appKey`、`jti`。运行时本地验签并校验快照中 `Consumer App`、`App Credential`（含 `credId` 未吊销/未过期）与版本级 `Subscription`，吊销前签发的 JWT 在吊销 SLA 内立即失效。
- **HMAC-SHA256 完整防重放窗口**：允许 `±300s` 时钟偏移，Nonce 过期时间严格设为 `expireEpochSec = requestTimestamp + 300 + 5`（覆盖超前请求近 600s 的有效窗口）；Redis 使用原子 `SET nonce:{appKey}:{nonce} 1 NX EXAT <expireEpochSec>`，本地降级使用 Caffeine 自定义 `Expiry` 保持完全一致的失效规则。

#### (3) 缓存前置白名单校验与权限收紧即时失效（Defense-in-Depth）
- **缓存前强校验（Step 4）**：在进入 L1/L2/陈旧缓存查找之前，先核验 `api_version.referenced_datasets` 中的所有表/索引是否全部仍在当前 `datasource.allowed_datasets` 内；若管理员收紧了白名单导致某表被移除，请求立即返回 `400 DATASET_NOT_ALLOWED`，**绝不会绕过查源校验命中旧缓存**。
- **全层级缓存 Epoch 失效（Step 6 & Fallback）**：
  - 缓存 Key 结构：`cache:resp:{apiVersionId}:{dsPolicyEpoch}:{apiCacheEpoch}:{sha256(normalizedParams)}`（L1 Caffeine、L2 Redis 与陈旧副本均携带 `dsPolicyEpoch` 与 `apiCacheEpoch`）。
  - 每次管理员收紧 `Datasource.allowed_datasets`（递增 `dsPolicyEpoch`）或变更 `API Version` 状态/脱敏规则/手动清缓存（递增 `apiCacheEpoch`）时，热同步事件驱动所有数据面节点**立刻清空受影响 API 的 L1 缓存并切换新 Epoch Key**，旧的 L2 与 `STALE_CACHE` 陈旧数据瞬间不可达。

#### (4) Redis Cluster 同槽原子日+月配额（访问管控，非正式计费）
- **单一权威来源**：日/月配额与 `quota_mode` 仅存于 `subscription`（`rate_limit_policy` 仅管 QPS）。
- **Redis Cluster 同槽 Key 设计（全部携带 `{subId}` Hash Tag）**：
  - 日计数键：`quota:{subId}:day:{yyyyMMdd}`
  - 月计数键：`quota:{subId}:month:{yyyyMM}`
  - 幂等预占标记键：`quota:{subId}:res:{requestId}`（TTL 10 分钟）
- **单 Lua 原子预占与幂等退还**：通过全部 5 层 QPS 限流后，在一条 Lua 脚本内同时校验并扣减日+月计数（同成同败）并写入 `quota:{subId}:res:{requestId}`；若最终响应为 `500/503/504` 或 `STATIC_JSON`/`STALE_CACHE` 降级，经单条 Lua 脚本原子校验删除预占标记并同步回滚日+月计数 `+1`（天然幂等）。崩溃口径：定位于非计费访问管控，进程在“预占后、响应/退还前”崩溃时保留已预占的 1 次扣除。

#### (5) 正交故障归属熔断 & Watchdog 续期 + 源端确认的物理并发租约
- **外层 `Datasource` 熔断器**：仅按 `failure_rate_threshold` 对底层基础设施/连通性故障熔断，**彻底禁用慢调用统计**，忽略 `QueryTimeoutException` 与 SQL/DSL 业务错误。
- **中层 `Data API` 熔断器**：统计单接口查询错误、超时与慢调用，**显式忽略底层基础设施/连通性故障异常**及并发拒绝异常。
- **物理并发租约的 Watchdog 续期、源端终止确认与恢复排空隔离**：
  1. **Watchdog 自动续期**：工作线程持有 Redis 并发租约期间（包含查询执行与取消阶段），后台 Watchdog 每 `leaseTtl / 3` 自动续期该租约；**只要源端查询还活着，租约绝不会因超过初始 TTL 而提前自动过期放回槽位**。
  2. **源端实际结束确认机制**：
     - **MySQL**：执行前对当前会话下发 **`SET SESSION MAX_EXECUTION_TIME = <ms>`**（提供可证明的服务端硬执行上限），并记录 `CONNECTION_ID()`；超时取消时先调 JDBC `Statement.cancel()`，若取消未立即返回，则通过管理连接执行 `KILL QUERY <conn_id>` 并核对 `INFORMATION_SCHEMA.PROCESSLIST` / `performance_schema.threads` 确认该查询已结束。
     - **Elasticsearch**：请求下发服务端 `timeout` 并附带唯一 `X-Opaque-Id = requestId`；取消时通过 `GET /_tasks?actions=*search*&detailed` 定位对应 `task_id` 并调用 `POST /_tasks/{task_id}/_cancel`，随后轮询 `GET /_tasks/{task_id}` 直至返回 `404` 确认任务真正结束（明确 ES 任务取消为协作式，在重聚合阶段可能延迟，租约在确认结束前持续由 Watchdog 持有，绝不提前归还）。
  3. **Redis 不可用与恢复排空隔离（Quarantine）**：
     - Redis 故障期间无法获取全局并发租约时，**严格拒绝所有新查源请求（`503 CONCURRENCY_LEASE_UNAVAILABLE`）**，仅允许通过白名单与鉴权校验的 L1 本地缓存命中或 `STATIC_JSON` 静态兜底服务。
     - 当出现“无法确认源端查询是否已结束”（如取消期间网络断连）或 **Redis 重启/断连恢复**（通过检测 Redis `SERVER run_id` 变化或断连重连事件识别）时：
       - 数据面各节点核查本地 `activeOrUnconfirmedQueries(physicalEndpointId)`；
       - 若任一节点仍有未排空/未确认终止的源端查询，或者 Redis 发生过重启丢态，则该 `Physical Endpoint` 自动进入 **排空隔离期（`503 ENDPOINT_DRAINING`）**，暂停所有新查源请求，直至满足以下任一可证明条件后解除：
         - **(a)** 所有在线数据面节点上报该物理实例的在途及未确认查询归零（或将存活工作线程的租约完整重新登记至新 Redis）；
         - **(b)** 经过该物理实例**可证明的源端硬执行上限**（MySQL 为 `max_query_execution_ms + grace`，ES 为所有挂起 `task_id` 确认消失或达到集群上限窗口）。
  4. **Redis 主副切换与物理租约复核**。同槽 Lua 通过 `INFO server replication` 读取实际执行脚本的主节点，以 `run_id` 和 `master_replid` 组成身份，并与 `{pe:id}:topology` 比较。身份变化或缺失时原子轮换 epoch 并开启排空，即使新主节点保留了旧 epoch 但丢失了租约也会拒绝新查源。正式调用和 Dry-Run 在取得 Datasource 租约并完成请求准备后，于发送 MySQL 查询或 Elasticsearch 搜索前再次校验主节点身份、epoch、排空状态和物理租约。Redis ACL 必须允许脚本执行 `INFO`。升级后已有物理端点首次遇到旧格式的身份时会进入一次排空，两个平面应协调升级。
     > **一致性边界**。Redis 异步复制可能丢失已确认的写入。最终校验和源端执行跨系统，若恰在两者之间发生切换，仍无法证明物理并发上限绝不被突破。需要严格零突破时，必须使用可由源端验证的 fencing 或等效的强一致性协调。

---

## 5. 一致性冷启动、事务连续水位线与受控 Dry-Run

### 5.1 新数据面节点一致性快照冷启动（Cold-Start Bootstrap）
扩容或重启拉起的新数据面节点严格按以下顺序完成冷启动，**全部成功前 Readiness 探针保持 `DOWN` 不接入任何流量**：
1. 对 Platform MySQL 8.0 开启单一只读事务，隔离级别设为 **`REPEATABLE READ`** 并执行 **`START TRANSACTION WITH CONSISTENT SNAPSHOT`**：
   - 在**同一个一致性 MVCC 视图**内读取 `metadata_sync_sequence.current_version` 记为 `snapshotVersion`，并全量加载全部有效元数据（`physical_endpoint`, `datasource`, `data_api`, `api_version`, `consumer_app`, `app_credential`, `subscription`, `rate_limit_policy`, `circuit_breaker_policy`）；
   - 提交只读事务，在内存中构造初始不可变快照，置 `localVersion = snapshotVersion`。
2. 建立 Redis Pub/Sub `dataapi:sync:events` 订阅（此时将收到的增量事件先放入内存缓冲队列，暂不应用）。
3. 同步拉取 `metadata_change_log WHERE version > localVersion ORDER BY version ASC`，按序补齐冷启动期间提交的所有增量变更，随后排空并按序应用缓冲队列中 `version > localVersion` 的事件。
4. 完成有序应用后，写入 `lastAppliedVerifiedAt = now`，注册节点活跃心跳 Key，并将 **Readiness 探针切换为 `UP`** 开始承接流量。

### 5.2 事务行锁序列化与连续水位线应用
1. **写侧（Control Plane）**：每次运行时变更在同一事务内执行 `SELECT current_version FROM metadata_sync_sequence WHERE id = 1 FOR UPDATE`，递增写回并插入 `metadata_change_log(version, ...)`；事务回滚不产生版本号空洞；事务提交后（`afterCommit`）再发 Redis Pub/Sub。
2. **读侧（Data Plane）**：`event.version == localVersion + 1` 直接增量应用；发现 `event.version > localVersion + 1`（漏通知）禁止跳号，立即查 `metadata_change_log` 补齐缺失区间后再推进 `localVersion`；每 `10s` 有序对账并完成应用后才刷新 `lastAppliedVerifiedAt` 续租。

### 5.3 控制面 Dry-Run 安全与预算治理
- **零明文防泄漏**：Dry-Run 必须经过完整 `Masking Rule` 管道，仅返回脱敏结果与 `maskingDiagnostics`。
- **计入物理库硬并发预算**：Dry-Run 须获取 `Physical Endpoint` Dry-Run 专属子槽（全局 `min(5, floor(max_cluster_concurrent * 0.1))`）+ 物理库全局并发租约（含 Watchdog 与源端终止确认）；强制超时 <= 5s、最大返回 <= 100 行，并走完整表白名单与 AST 审计。

### 5.4 Schema Drift 巡检
- 支持手动刷新与定时异步巡检，比对 `schema_hash` 后仅标记受影响的 `Data API`（`DRIFT_DETECTED`）并发出告警，绝不静默修改已发布 `API Version`。

---

## 6. 对外 API 契约与平台管理接口规范

### 6.1 运行时 Data API 协议契约（Data Plane）

- **统一路由**：`{GET|POST} /api/{workspaceCode}/{versionTag}/{apiPath}`
- **统一响应信封**：

```json
{
  "code": "0",
  "message": "ok",
  "requestId": "req_01JXYZ9A8B7C6D5E4F",
  "data": [
    {
      "orderId": "ORD-20260001",
      "customerMobile": "138****5678",
      "amount": 299.00
    }
  ],
  "page": {
    "mode": "OFFSET",
    "page": 1,
    "pageSize": 20,
    "total": 152,
    "hasMore": true,
    "nextCursor": null
  }
}
```

- **标准 HTTP 状态码与业务错误码体系**：

| HTTP 状态码 | `code` 示例 | 触发场景 |
| :--- | :--- | :--- |
| `200` | `0` | 正常返回（含 L1/L2 缓存命中或 `STATIC_JSON`/`STALE_CACHE` 降级，通过响应头区分） |
| `400` | `PARAM_INVALID` / `PAGINATION_DEPTH_EXCEEDED` / `DATASET_NOT_ALLOWED` | 缺参、类型错误、排序不在白名单、浅分页超限、越权表查询（含缓存前白名单拦截） |
| `401` | `AUTH_SIGNATURE_INVALID` / `AUTH_TOKEN_EXPIRED` / `AUTH_CREDENTIAL_REVOKED` / `AUTH_REPLAY_DETECTED` | HMAC 验签失败、重放拦截、Bearer Token 过期或签发凭证已吊销 |
| `403` | `SUBSCRIPTION_VERSION_NOT_GRANTED` / `APP_SUSPENDED` | 应用未订阅该具体 `API Version`、订阅未通过/已吊销/过期 |
| `404` | `API_NOT_FOUND` | 路径不存在或对应 `API Version` 未处于 `PUBLISHED`/`DEPRECATED` 状态 |
| `429` | `RATE_LIMIT_EXCEEDED` / `QUOTA_EXCEEDED` | 命中五层 QPS `Rate Limit` 或 `Subscription` 日/月 `Quota` |
| `503` | `DS_CIRCUIT_OPEN` / `API_CIRCUIT_OPEN` / `CONCURRENCY_BUDGET_EXHAUSTED` / `CONCURRENCY_LEASE_UNAVAILABLE` / `ENDPOINT_DRAINING` / `SNAPSHOT_LEASE_EXPIRED` / `REDIS_STRICT_GUARD_UNAVAILABLE` | 两级熔断、物理并发槽满、Redis 不可用拒新查源、物理实例排空隔离期、节点同步租约过期或强安全模式 Redis 故障 |
| `504` | `QUERY_TIMEOUT` | 底层 MySQL/ES 查询超过超时上限 |

### 6.2 控制面与自助门户核心接口分区（Control Plane）
- **认证与账号**（`/console-api/auth/**`, `/portal-api/auth/**`）：`Sa-Token` 登录/登出、角色查询，预留 `SsoAuthenticator` SPI。
- **管理台接口（`/console-api/v1/**`）**：`Physical Endpoints`、`Workspaces & Members`、`Datasources & Datasets`（发布引用后冻结物理库/库名与白名单扩张，支持收紧白名单并自动联动缓存失效）、`Data APIs & Versions`（冻结路由、版本绑定数据源、脱敏 Dry-Run、发布/废弃/下线、清缓存）、`Governance`、`Observability`。
  - 管理端 `Consumer App` 列表仅包含调用方在授权 Workspace 内 Data API 上拥有 Subscription 的应用；`Physical Endpoint` 列表仅包含授权 Workspace 内 Datasource 实际引用的实例。SUPER_ADMIN 未指定 Workspace 时可看全量；无 Workspace 开发者只能得到空列表，指定未加入的 Workspace 返回 403。
  - Data API 列表支持复选并批量归类，每次 1～200 个且必须属于同一 Workspace；后端在单个事务内校验角色并统一使用分类正式名称，支持选择已有分类或创建新分类，不改变 API Version 的查询契约。分类侧栏可直接新增分类，并通过上移/下移调整完整顺序；排序事务要求提交全部分类 ID，删除分类仅将关联 API 归入「未分类」，不会删除 API。
- **自助门户接口（`/portal-api/v1/**`）**：按版本展示的 API 市场、OpenAPI 3.0 导出与多语言示例、`Consumer App` 与多凭证轮换/吊销、版本级 `Subscription` 申请与配额监控。

---

## 7. 统一前端架构（Vue 3 + TypeScript Monorepo）

前端保留 `packages/shared`（HTTP 客户端、共享类型、组件按需注册与主题），管理与门户能力统一由 `apps/console` 构建部署。登录后通过 `/console-api/auth/me` 与 Workspace 列表确定身份：所有用户均可访问 API 开放市场、应用凭证和版本订阅；Workspace 成员可访问概览、Data API、数据源与日志；仅 `SUPER_ADMIN` / `WORKSPACE_ADMIN` 可进入流量治理与审批。Vue Router 在导航时执行同样的角色检查，页面组件按需加载，后端仍是权限判定的最终权威。

---

## 8. 分阶段交付路线图与核心验收标准（Milestones）

| 阶段 | 核心交付物 | 关键验收用例（含故障注入与并发演练） |
| :--- | :--- | :--- |
| **M1：工程底座与核心查询闭环** | Maven 多模块骨架 + Flyway 建表 + Docker Compose（MySQL 8 / Redis 7 / ES 8）+ `Physical Endpoint` & `Datasource`（发布后冻结库范围、收紧白名单触发 `policyEpoch` 缓存失效、AES 加密、表白名单、HikariCP / ES RestClient）+ `Data API` / `API Version`（冻结路由、版本绑定数据源、Orange + JSqlParser + ES DSL）+ 事务行锁 `metadata_sync_sequence`/`metadata_change_log` 热同步 + **一致性快照冷启动**与租约探针 | 1) MySQL/ES 发布 v1 API 成功查出脱敏数据，越权表和未授权 `schema.table` 被 AST 拦截，同实例精确授权跨库 JOIN 可执行；<br>2) **已发布引用中的 Datasource 禁止原地切库或扩大白名单；收紧白名单后 L1/L2/陈旧缓存立即失效且缓存前拦截生效**；<br>3) **事务回滚、并发提交、人工丢弃 Pub/Sub 通知**场景下水位线绝不卡死且完整补齐；<br>4) **扩容冷启动期间同步吊销凭证，新节点置 Ready 接流时旧凭证已失效**；<br>5) MetaDB 失联超 60s，节点 Readiness 翻红并 `503` 拒单 |
| **M2：版本级鉴权、同槽配额与正交熔断** | `Consumer App` + `App Credential`（HMAC 600s Nonce + 含 `credId` 的 Bearer JWT）+ 版本级 `Subscription` 审批 + 五层 `Bucket4j` QPS 限流 + **`{subId}` 同槽 Redis Cluster 兼容单 Lua 日+月预占/幂等退还** + 正交两级 `Resilience4j` 熔断 + **Watchdog 续期/源端终止确认/Redis 恢复排空隔离**并发租约 + L1/L2 响应缓存 | 1) 切库或发 v2 新字段，v1 订阅不自动覆盖 v2；<br>2) **吊销凭证前签发的 JWT 在吊销 SLA 内失效**；<br>3) 时钟超前 `+299s` 的 HMAC 请求在近 600s 内重放均被拦截；<br>4) **报表 API 持续慢（超慢调用阈值）但成功返回，同库点查 API 始终正常，Datasource 熔断器保持 CLOSED**；<br>5) **Redis Cluster 模式下日+月预占与退还单 Lua 无 CROSSSLOT 报错**，429/504/静态降级不扣配额且退还幂等；<br>6) **构造慢查询活过初始租约 TTL（Watchdog 续期不提前释放），模拟 Redis 宕机与重启恢复：故障期拒绝新查源（L1 缓存与静态兜底可服务），恢复后排空隔离至旧查询确认结束或达源端执行上限，全过程物理并发严格 <= 40** |
| **M3：可观测性、Schema 巡检与 OpenAPI** | Micrometer + Prometheus + Redis 分钟级指标 + 异步批量 MySQL 分区 `Access Log` + Schema Drift 巡检 + OpenAPI 3.0 导出与受控脱敏 Dry-Run | 1) 大盘实时呈现指标，按 `requestId` 检索分区审计日志；<br>2) 表删列自动触发 API Drift 告警且不改线上版本；<br>3) Dry-Run 零明文泄漏且受物理库 Dry-Run 子并发天花板约束 |
| **M4：统一前端与集成联调** | `pnpm` Monorepo（`packages/shared` + 单一 `apps/console`）按身份组合管理与门户菜单 + 端到端集成测试与故障回归 | 研发在同一站点完成全流程配置治理；业务方使用同一次登录自助申请版本订阅、换钥、查文档并成功调用 |
