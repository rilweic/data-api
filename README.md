# Data API Platform

企业级只读数据服务平台（Java 17 + Spring Boot 3.4 + Vue 3），支撑将多类型底层数据源（**MySQL** 与 **Elasticsearch 7.10+/8.x**）安全、可控、高可用地转化为标准化 REST API，并提供企业级调用频率控制、配额治理、正交熔断隔离与开发者自助门户。

---

## 核心特性

- **控制面与数据面物理拆分**：`data-api-control-plane` 负责配置、审批、调试与监控；无状态 `data-api-data-plane` 负责高并发只读查询与流量治理，支持独立水平扩容。
- **MySQL & Elasticsearch 双模式查询**：支持单表/索引可视化向导与参数化原生查询模板（MyBatis `XMLLanguageDriver` 动态 SQL / 结构化 ES Query DSL，模板标签与 `test` / `collection` 表达式经白名单校验，禁止 OGNL 静态调用、`<bind>`、`<sql>` / `<include>` 与 `${}`）；MySQL TEMPLATE 支持多表 JOIN 及同一 Physical Endpoint 内精确 `schema.table` 白名单授权的跨 Database JOIN（WIZARD 仍限默认库单表），不支持跨实例 JOIN。低层 `RestClient` 同时兼容 ES 7.x 与 8.x。
- **纵深安全防线**：
  - 一期严格只读边界，`JSqlParser` AST 审计拦截 DML/DDL、未授权跨库、危险函数与 `${}` 直拼；同实例跨库必须逐项配置 `schema.table` 白名单；ES 递归拦截 `script`/`painless`。
  - `Datasource` 数据范围冻结（发布引用后禁止切库与扩大 `allowed_datasets` 白名单），收紧白名单即刻触发缓存前拦截与 L1/L2/陈旧缓存 Epoch 失效。
  - 字段级 `Masking Rule` 脱敏，控制面 Dry-Run 强制零明文回显（仅返回脱敏结果与脱敏诊断信息）并计入物理库子并发预算；规则在草稿/发布时校验字段、策略与正则可编译性，Dry-Run 若规则未命中任何结果列会拒绝返回。
- **M2M 版本级授权与实时吊销**：
  - `Subscription` 严格绑定到具体 `API Version`，新版本不自动继承旧授权；支持 `OPEN` 自动审批与 `RESTRICTED` 人工审批。
  - 同一套 `App Credential`（AES-256-GCM 加密存储，支持最多 2 组无感轮换）同时支持 **OAuth2 Client Credentials（含 `credId` 的短期 Bearer JWT）** 与 **HMAC-SHA256 请求签名（600s 完整防重放窗口，原子 `SET ... NX EXAT`）**；`strictReplayCheck` 默认开启，Redis 故障时拒绝请求而不是退化为单节点 nonce 缓存。
- **精细化流量治理与容错**：
  - **五层分布式 QPS 限流**：`Physical Endpoint -> Datasource -> Data API -> Consumer App -> Subscription`（Redis+Lua 令牌桶，Redis 故障自动降级本地 `Bucket4j`）。
  - **Redis Cluster 同槽 `{subId}` 原子日+月配额**：先全层 QPS 校验再原子预占，5xx / `STATIC_JSON` / `STALE_CACHE` 降级按 `requestId` 幂等退还，`429` 绝不误扣配额。
  - **正交两级熔断（Resilience4j）**：外层 `Datasource` 熔断器仅隔离底层连通性故障（禁用慢调用），内层 `Data API` 熔断器隔离单接口查询错误与慢调用（忽略底层基础设施异常），报表慢查询绝不拖垮同库点查。
  - **严格物理硬并发租约**：跨 `Workspace` 归并 `Physical Endpoint` 总预算，工作线程 Watchdog 续期、底层查询真正结束/取消后释放，Redis 不可用拒新查源、重启恢复自动排空隔离（`503 ENDPOINT_DRAINING`）。
- **无空洞热同步与可观测性**：
  - `metadata_sync_sequence` 同事务 `FOR UPDATE` 分配严格连续版本号，`REPEATABLE READ` 一致性快照冷启动，60s 租约超期自动摘流拒单。
  - Micrometer + `/actuator/prometheus` 指标、Redis 分钟级大盘趋势、异步批量落盘 MySQL 按天分区 `access_log`、Schema Drift 自动巡检与 OpenAPI 3.0.3 导出。
- **Ant Design 5 风格统一前端**：单一 `apps/console` 站点整合研发管理与调用方自助门户，通过平台角色和 Workspace 角色动态显示菜单与操作能力。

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
    └── apps/console/                  # 统一管理与开发者门户 (开发端口 5173)
```

---

## 环境依赖

| 组件 | 版本要求 | 说明 |
| :--- | :--- | :--- |
| **JDK** | Java 17+ | 后端编译与运行 |
| **Maven** | 3.9+ | 后端构建与打包 |
| **Node.js / pnpm** | Node 20+ / pnpm 10+ | 统一前端开发与构建 |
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

# Portal 调用示例使用的公网数据面地址（生产环境必须修改）
export DATA_API_GATEWAY_PUBLIC_BASE_URL="https://api.example.com"

# 首次初始化管理员账号密码（仅首次建库或管理员未初始化时生效，长度 >= 8）
export DATA_API_INIT_ADMIN_PASSWORD="ChangeMe!2026"
```

### 2. 启动本地依赖与后端热更新服务（命令行模式）

项目已在 `data-api-control-plane` 与 `data-api-data-plane` 接入 `spring-boot-devtools`（标记为 `<optional>true</optional>`，不会打入生产发布包），并配置多模块 `target/classes` 热监控。

如本机尚未运行 MySQL、Redis、ES 和 Prometheus，可执行：

```bash
docker compose -f deploy/docker-compose.yml up -d
```

首次运行前，先将基础子模块安装到本地 Maven 仓库一次：

```bash
mvn -f backend/pom.xml install -DskipTests
```

然后按需启动热更新服务（若 `8080` 端口被占用，可通过 `CONTROL_PLANE_PORT=18080 DATA_PLANE_PORT=18081` 覆盖）：

```bash
# 终端 1：启动控制面（激活 dev Profile 开启 DevTools 热重启）
mvn -f backend/pom.xml -pl data-api-control-plane spring-boot:run \
  -Dspring-boot.run.profiles=dev

# 终端 2：启动数据面（激活 dev Profile 开启 DevTools 热重启）
mvn -f backend/pom.xml -pl data-api-data-plane spring-boot:run \
  -Dspring-boot.run.profiles=dev

# 终端 3：启动自动增量编译监听（不依赖 IDEA，改完任意模块 Java/YAML 保存后自动编译并触发热重启）
./scripts/dev-watch-compile.sh
```

> 若不启动 `dev-watch-compile.sh`，也可以在修改完后端代码后手动执行一次 `mvn -f backend/pom.xml compile`，正在运行的控制面与数据面会在 1~2 秒内自动完成热重载。

### 3. 启动统一前端界面（自带 Vite HMR 毫秒级热更新）

```bash
pnpm --dir frontend install

# 若后端为 18080，可通过 CONTROL_PLANE_PORT 指定；默认代理到 8080
CONTROL_PLANE_PORT=18080 pnpm --dir frontend dev
```

> 统一站点使用一次 Console 登录访问管理与自助门户能力。纯开发者可看到 API 市场、应用凭证和订阅；Workspace 成员按空间角色看到管理、治理与审计菜单。后端接口仍强制校验角色、Workspace 成员资格与 Consumer App 归属。

### 4. 在 IntelliJ IDEA 中运行与热更新

如果后续需要在 IntelliJ IDEA 中进行断点调试与热更新，按以下步骤配置即可：

1. **导入工程与配置 JDK 17**
   - 在 IDEA 中打开仓库根目录 `/path/to/data-api`（或直接导入 `backend/pom.xml` 为 Maven Project）。
   - 打开 `File -> Project Structure -> Project`，将 **SDK** 与 **Language level** 设置为 **Java 17**。
   - 在右侧 **Maven** 面板中确认所有子模块（`data-api-common` ~ `data-api-data-plane`）均已正常解析，可先执行一次 `Lifecycle -> compile`。
2. **创建两个 Spring Boot 运行配置**
   - **Control Plane**：Main class 选 `com.dataapi.controlplane.ControlPlaneApplication`
   - **Data Plane**：Main class 选 `com.dataapi.dataplane.DataPlaneApplication`
   - 两个配置均填写：
     - **Active profiles**：`dev`
     - **Environment variables**（按本机环境替换，切勿使用 `admin123`）：
       ```text
       CONTROL_PLANE_PORT=18080;DATA_PLANE_PORT=18081;DATA_API_MYSQL_HOST=127.0.0.1;DATA_API_MYSQL_PORT=13306;DATA_API_MYSQL_DB=data_api_platform;DATA_API_MYSQL_USER=root;DATA_API_MYSQL_PASSWORD=root;DATA_API_REDIS_HOST=127.0.0.1;DATA_API_REDIS_PORT=6379;DATA_API_AES_MASTER_KEY=<32字节Base64密钥>;DATA_API_JWT_SECRET=<32位以上随机密钥>
       ```
       > 首次初始化管理员密码时，仅需在 Control Plane 的环境变量里临时追加 `DATA_API_INIT_ADMIN_PASSWORD=<强密码>`，启动完成后即可移除。
3. **开启 IDEA 自动热更新（DevTools + HotSwap）**
   - **手动触发（推荐，可控性强）**：修改代码后直接按 `Cmd + F9`（macOS）或 `Ctrl + F9`（Windows/Linux）执行 **Build Project**，DevTools 会自动在 1~2 秒内热重启；在 **Debug 模式**下修改方法体内部代码时，还会触发 JVM HotSwap 零重启生效。
   - **保存自动触发（可选）**：
     1. 打开 `Settings -> Build, Execution, Deployment -> Compiler`，勾选 **Build project automatically**；
     2. 打开 `Settings -> Advanced Settings`，勾选 **Allow auto-make to start even if developed application is currently running**。
4. **先启 Control Plane，再启 Data Plane，最后启前端**
   - 在 IDEA 中先后点击 `ControlPlaneApplication` 和 `DataPlaneApplication` 的 Run / Debug 按钮。
   - 在 IDEA 内置 Terminal 中运行 `CONTROL_PLANE_PORT=18080 pnpm --dir frontend dev` 即可实现前后端全栈热更新联调。

---

## 一体化打包与生产部署（`data-api-assembly`）

### 1. 构建发布包

```bash
# 1) 先构建 Vue 3 统一前端静态资源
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
│   └── nginx-example.conf  # Nginx 统一前端、控制面与网关反向代理参考配置
├── lib/
│   ├── data-api-control-plane.jar
│   └── data-api-data-plane.jar
├── ui/
│   └── console/            # 统一前端静态产物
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

> 生产部署可将 `ui/console` 统一前端托管于 Nginx，参考 [conf/nginx-example.conf](./backend/data-api-assembly/src/main/conf/nginx-example.conf)。如需接入 Prometheus，抓取数据面 `/actuator/prometheus` 即可。

---

## Data API 调用示例

统一路由格式：`{GET|POST} /api/{workspaceCode}/{versionTag}/{apiPath}`

`versionTag` 仅允许字母、数字、`.`、`_`、`-`（1–32 字符，字母或数字开头）；`apiPath` 必须以 `/` 开头，只允许字母、数字、`/`、`_`、`-`、`.`，且拒绝 `..` 与 `//`；`httpMethod` 仅支持 `GET` / `POST`。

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

# 前端严格 TypeScript 检查与统一站点生产构建
pnpm --dir frontend build
```
