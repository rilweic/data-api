# Data API Platform

企业级只读数据服务平台（Java 17 + Spring Boot 3.4 + Vue 3），支撑将多类型底层数据源（**MySQL** 与 **Elasticsearch 7.10+/8.x**）安全、可控、高可用地转化为标准化 REST API，并提供企业级调用频率控制、配额治理、正交熔断隔离与开发者自助门户。

---

## 核心特性

- **控制面与数据面物理拆分**：`data-api-control-plane` 负责配置、审批、调试与监控；无状态 `data-api-data-plane` 负责高并发只读查询与流量治理，支持独立水平扩容。
- **MySQL & Elasticsearch 双模式查询**：支持单表/索引可视化向导与参数化原生查询模板（MyBatis `XMLLanguageDriver` 动态 SQL / 结构化 ES Query DSL），低层 `RestClient` 同时兼容 ES 7.x 与 8.x。
- **纵深安全防线**：
  - 一期严格只读边界，`JSqlParser` AST 审计拦截 DML/DDL、跨库前缀、危险函数与 `${}` 直拼；ES 递归拦截 `script`/`painless`。
  - `Datasource` 数据范围冻结（发布引用后禁止切库与扩大 `allowed_datasets` 白名单），收紧白名单即刻触发缓存前拦截与 L1/L2/陈旧缓存 Epoch 失效。
  - 字段级 `Masking Rule` 脱敏，控制面 Dry-Run 强制零明文回显（仅返回脱敏结果与脱敏诊断信息）并计入物理库子并发预算。
- **M2M 版本级授权与实时吊销**：
  - `Subscription` 严格绑定到具体 `API Version`，新版本不自动继承旧授权；支持 `OPEN` 自动审批与 `RESTRICTED` 人工审批。
  - 同一套 `App Credential`（AES-256-GCM 加密存储，支持最多 2 组无感轮换）同时支持 **OAuth2 Client Credentials（含 `credId` 的短期 Bearer JWT）** 与 **HMAC-SHA256 请求签名（600s 完整防重放窗口，原子 `SET ... NX EXAT`）**。
- **精细化流量治理与容错**：
  - **五层分布式 QPS 限流**：`Physical Endpoint -> Datasource -> Data API -> Consumer App -> Subscription`（Redis+Lua 令牌桶，Redis 故障自动降级本地 `Bucket4j`）。
  - **Redis Cluster 同槽 `{subId}` 原子日+月配额**：先全层 QPS 校验再原子预占，5xx / `STATIC_JSON` / `STALE_CACHE` 降级按 `requestId` 幂等退还，`429` 绝不误扣配额。
  - **正交两级熔断（Resilience4j）**：外层 `Datasource` 熔断器仅隔离底层连通性故障（禁用慢调用），内层 `Data API` 熔断器隔离单接口查询错误与慢调用（忽略底层基础设施异常），报表慢查询绝不拖垮同库点查。
  - **严格物理硬并发租约**：跨 `Workspace` 归并 `Physical Endpoint` 总预算，工作线程 Watchdog 续期、底层查询真正结束/取消后释放，Redis 不可用拒新查源、重启恢复自动排空隔离（`503 ENDPOINT_DRAINING`）。
- **无空洞热同步与可观测性**：
  - `metadata_sync_sequence` 同事务 `FOR UPDATE` 分配严格连续版本号，`REPEATABLE READ` 一致性快照冷启动，60s 租约超期自动摘流拒单。
  - Micrometer + `/actuator/prometheus` 指标、Redis 分钟级大盘趋势、异步批量落盘 MySQL 按天分区 `access_log`、Schema Drift 自动巡检与 OpenAPI 3.0.3 导出。
- **Ant Design 5 风格双端前端**：`pnpm` Monorepo 拆分内部研发管理台（`apps/console`）与调用方自助门户（`apps/portal`）。

---

## 文档导航

- 领域通用语言词汇表：[CONTEXT.md](./CONTEXT.md)
- 系统架构与详细设计：[docs/architecture.md](./docs/architecture.md)
- 架构决策记录（ADR）：
  - [ADR-0001：控制面与数据面物理拆分](./docs/adr/0001-split-control-and-data-planes.md)
  - [ADR-0002：一期严格限定只读数据服务边界](./docs/adr/0002-read-only-data-service-boundary.md)
  - [ADR-0003：MySQL 与 ES 双模式原生查询定义](./docs/adr/0003-dual-mode-native-query-authoring.md)
  - [ADR-0004：选用 Bucket4j + Resilience4j 替代 Sentinel](./docs/adr/0004-bucket4j-and-resilience4j-over-sentinel.md)
  - [ADR-0005：成熟开源组件组装替代内嵌 magic-api](./docs/adr/0005-composable-oss-stack-over-embedded-magic-api.md)
  - [ADR-0006：使用低层 Elasticsearch RestClient 兼容多版本](./docs/adr/0006-low-level-es-rest-client-for-multi-version-compat.md)
  - [ADR-0007：正交熔断故障归属与物理硬并发天花板](./docs/adr/0007-orthogonal-circuit-breakers-and-cluster-concurrency-budget.md)
  - [ADR-0008：事务连续水位线、一致性冷启动与配额契约](./docs/adr/0008-sync-watermark-staleness-lease-and-redis-degradation.md)

---

## 仓库结构

```text
data-api/
├── CONTEXT.md                         # 领域词汇表
├── docs/                              # 架构文档与 ADR (0001 ~ 0008)
├── backend/                           # Java 17 + Spring Boot 3.4 Maven 多模块工程
│   ├── data-api-common/               # 响应信封、错误码、AES-256-GCM、HMAC/JWT、脱敏服务
│   ├── data-api-domain/               # MyBatis-Plus 实体/Mapper、不可变运行时快照
│   ├── data-api-datasource/           # HikariCP / ES RestClient 连接池、AST 审计、MySQL/ES 执行器、元数据采集
│   ├── data-api-governance/           # 五层限流、{subId} 同槽配额、正交熔断、Watchdog 并发租约、L2 缓存
│   ├── data-api-control-plane/        # 控制面服务 (默认端口 8080)：Console & Portal API、Flyway、OpenAPI、Dry-Run
│   ├── data-api-data-plane/           # 数据面网关 (默认端口 8081)：冷启动、热同步、鉴权、执行管道、异步日志
│   └── data-api-assembly/             # 一体化发布打包模块 (生成 tar.gz 与启停脚本)
└── frontend/                          # Vue 3 + TypeScript + pnpm Workspace Monorepo
    ├── packages/shared/               # Ant Design 5 主题样式、共享类型与 HTTP 客户端
    ├── apps/console/                  # 内部研发与管理员工作台 (开发端口 5173)
    └── apps/portal/                   # 调用方开发者自助门户 (开发端口 5174)
```

---

## 环境依赖

| 组件 | 版本要求 | 说明 |
| :--- | :--- | :--- |
| **JDK** | Java 17+ | 后端编译与运行 |
| **Maven** | 3.9+ | 后端构建与打包 |
| **Node.js / pnpm** | Node 20+ / pnpm 10+ | 前端双端开发与构建 |
| **MySQL** | 8.0+ | 平台元数据库（默认库名 `data_api_platform`，启动自动建表）及目标业务库 |
| **Redis** | 7.x（单机或 Cluster） | 分布式限流、配额、物理并发租约、热同步广播、缓存与实时指标 |
| **Elasticsearch** | 7.10+ 或 8.x | 目标 ES 数据源（可选，仅接入 ES 数据源时需要） |

---

## 快速开始（本地开发）

### 1. 配置必填安全密钥与中间件环境变量

> **安全加固说明**：系统不再内置默认 `admin` 密码、AES 主密钥或 JWT 密钥。启动前必须显式配置外部密钥；首次初始化空库时需传入 `DATA_API_INIT_ADMIN_PASSWORD`（至少 8 位）完成管理员密码初始化，完成后可移除该环境变量。

```bash
export DATA_API_MYSQL_HOST=127.0.0.1
export DATA_API_MYSQL_PORT=13306
export DATA_API_MYSQL_DB=data_api_platform
export DATA_API_MYSQL_USER=root
export DATA_API_MYSQL_PASSWORD=root

export DATA_API_REDIS_HOST=127.0.0.1
export DATA_API_REDIS_PORT=6379
export DATA_API_REDIS_PASSWORD=""

# 必填：随机 32 字节 Base64 AES 主密钥与 >=32 字节 JWT 签名密钥
export DATA_API_AES_MASTER_KEY="$(openssl rand -base64 32)"
export DATA_API_JWT_SECRET="$(openssl rand -hex 32)"

# 首次初始化管理员账号密码（仅首次建库或管理员未初始化时生效，长度 >= 8）
export DATA_API_INIT_ADMIN_PASSWORD="ChangeMe!2026"
```

### 2. 启动后端服务

```bash
# 终端 1：启动控制面（默认 8080，自动执行 Flyway 迁移并按 DATA_API_INIT_ADMIN_PASSWORD 初始化管理员）
mvn -f backend/pom.xml -pl data-api-control-plane spring-boot:run

# 终端 2：启动数据面（默认 8081，完成一致性冷启动后 Readiness 置为 UP）
mvn -f backend/pom.xml -pl data-api-data-plane spring-boot:run
```

### 3. 启动前端双端界面

```bash
pnpm --dir frontend install

# 终端 3：研发管理台 Console (http://localhost:5173，需 PLATFORM_ADMIN / WORKSPACE_ADMIN / API_DEVELOPER 角色)
pnpm --dir frontend dev:console

# 终端 4：开发者自助门户 Portal (http://localhost:5174，与 Console 会话物理隔离)
pnpm --dir frontend dev:portal
```

> Console 与 Portal 使用独立会话作用域（`console` / `portal`），退出登录会同时吊销服务端会话；控制面所有配置、审批与凭证签发操作均强制校验角色权限、Workspace 成员资格与 Consumer App 归属。

---

## 一体化打包与生产部署（`data-api-assembly`）

### 1. 构建发布包

```bash
# 1) 先构建 Vue 3 双端静态资源
pnpm --dir frontend build

# 2) 使用 Maven Assembly 打出一体化 tar.gz 包
mvn -f backend/pom.xml package -DskipTests
```

打包完成后产物位于：`backend/data-api-assembly/target/data-api-platform-0.1.0-SNAPSHOT.tar.gz`，解压后目录结构如下：

```text
data-api-platform-0.1.0-SNAPSHOT/
├── bin/
│   ├── env.sh              # 统一环境变量、JVM 参数与中间件配置
│   ├── control-plane.sh    # 控制面启停脚本 (start|stop|restart|status)
│   ├── data-plane.sh       # 数据面启停脚本 (start|stop|restart|status)
│   ├── start-all.sh        # 一键按序启动（先控制面后数据面，自动等待健康/就绪探针）
│   ├── stop-all.sh         # 一键按序优雅停机（先数据面排空刷盘日志，再停控制面）
│   └── status-all.sh       # 查看全服务运行状态与健康探针
├── conf/
│   ├── control-plane.yml   # 控制面外置配置
│   ├── data-plane.yml      # 数据面外置配置
│   └── nginx-example.conf  # Nginx 双端与网关反向代理参考配置
├── lib/
│   ├── data-api-control-plane.jar
│   └── data-api-data-plane.jar
├── ui/
│   ├── console/            # 研发管理台静态产物
│   └── portal/             # 开发者门户静态产物
├── logs/                   # 运行日志目录（自动创建）
└── run/                    # PID 文件目录（自动创建）
```

### 2. 解压与启停

```bash
tar -xzf data-api-platform-0.1.0-SNAPSHOT.tar.gz
cd data-api-platform-0.1.0-SNAPSHOT

# 必须先配置外部加密密钥与数据库密码（也可写入 bin/env.sh）
export DATA_API_AES_MASTER_KEY="$(openssl rand -base64 32)"
export DATA_API_JWT_SECRET="$(openssl rand -hex 32)"
export DATA_API_MYSQL_PASSWORD="your-mysql-password"
# 首次初始化管理员密码（完成初始化后可取消设置）
export DATA_API_INIT_ADMIN_PASSWORD="ChangeMe!2026"

CONTROL_PLANE_PORT=8080 DATA_PLANE_PORT=8081 ./bin/start-all.sh

# 查看状态（自动探测 /actuator/health 与 /actuator/health/readiness）
./bin/status-all.sh

# 单独启停某个服务
./bin/data-plane.sh restart

# 一键优雅停机
./bin/stop-all.sh
```

> 生产部署可将 `ui/console` 与 `ui/portal` 托管于 Nginx，参考 [conf/nginx-example.conf](./backend/data-api-assembly/src/main/conf/nginx-example.conf)。如需接入 Prometheus，抓取数据面 `/actuator/prometheus` 即可。

---

## Data API 调用示例

统一路由格式：`{GET|POST} /api/{workspaceCode}/{versionTag}/{apiPath}`

### 方式一：OAuth2 Client Credentials（Bearer JWT）

```bash
# 1. 使用 AppKey / AppSecret 换取短期 Bearer JWT（内嵌 credId，凭证吊销即时失效）
TOKEN=$(curl -s -X POST "http://127.0.0.1:8081/oauth/token" \
  -H "Content-Type: application/json" \
  -d '{"grantType":"client_credentials","clientId":"YOUR_APP_KEY","clientSecret":"YOUR_APP_SECRET"}' \
  | jq -r '.data.access_token')

# 2. 调用已订阅的 Data API 版本
curl -i "http://127.0.0.1:8081/api/default/v1/orders/search?page=1&pageSize=20" \
  -H "Authorization: Bearer $TOKEN"
```

### 方式二：HMAC-SHA256 请求签名

在请求头携带 `X-App-Key`、`X-Timestamp`（Epoch 秒，允许 ±300s 偏移）、`X-Nonce`（UUID）、`X-Signature`（使用 `AppSecret` 对 `METHOD\nPATH\nSORTED_QUERY\nSHA256(BODY)\nTIMESTAMP\nNONCE` 计算 HMAC-SHA256 十六进制签名）。自助门户的「OpenAPI 文档」抽屉会自动生成对应接口的 `curl` / Python / Java 完整调用代码。

### 常见返回状态码

| HTTP | 错误码示例 | 含义 |
| :--- | :--- | :--- |
| `200` | `0` | 成功（`X-DataApi-Cache` 标识 `MISS/HIT-L1/HIT-L2`，`X-DataApi-Fallback` 标识降级） |
| `400` | `PARAM_INVALID` / `DATASET_NOT_ALLOWED` / `PAGINATION_DEPTH_EXCEEDED` | 参数非法、越权查询白名单外数据或浅分页超限 |
| `401` | `AUTH_SIGNATURE_INVALID` / `AUTH_CREDENTIAL_REVOKED` / `AUTH_REPLAY_DETECTED` | 验签失败、凭证已吊销（含吊销前签发的 JWT）或重放攻击 |
| `403` | `SUBSCRIPTION_VERSION_NOT_GRANTED` / `APP_SUSPENDED` | 应用未获得该具体 `API Version` 订阅授权 |
| `429` | `RATE_LIMIT_EXCEEDED` / `QUOTA_EXCEEDED` | 触发五层 QPS 限流或日/月配额上限 |
| `503` | `DS_CIRCUIT_OPEN` / `API_CIRCUIT_OPEN` / `CONCURRENCY_LEASE_UNAVAILABLE` / `ENDPOINT_DRAINING` / `SNAPSHOT_LEASE_EXPIRED` | 熔断、并发租约不可用、物理实例恢复排空或同步租约过期 |
| `504` | `QUERY_TIMEOUT` | 底层查询超时 |

---

## 测试与验证

```bash
# 运行全 6 模块单元测试 + 真实环境（MySQL/Redis/ES）故障注入集成测试
mvn -f backend/pom.xml test

# 前端严格 TypeScript 检查与双端生产构建
pnpm --dir frontend build
```
