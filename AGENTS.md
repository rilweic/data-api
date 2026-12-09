# AGENTS.md

本文件面向首次接触本仓库的 AI 编码代理。修改代码前先阅读本文件，并按变更范围查阅 `README.md`、`CONTEXT.md`、`docs/architecture.md` 与相关 ADR。项目文档和界面主要使用中文；领域术语保留英文，并遵循 `CONTEXT.md` 的通用语言，不要自行换成 Project、Tenant、Database、API Key 等同义词。

## 1. 项目概述

Data API Platform 是企业级只读数据服务平台，把 MySQL 与 Elasticsearch 中的数据发布为受控 REST API。核心能力包括：

- MySQL / Elasticsearch 单 Dataset 可视化向导和参数化原生 Query Template。
- 不可变 API Version、版本级 Subscription、Consumer App 与 App Credential。
- OAuth2 Client Credentials（短期 Bearer JWT）和 HMAC-SHA256 两种 M2M 鉴权。
- Dataset 白名单、SQL AST / ES DSL 安全审计、字段级 Masking Rule。
- 五层 QPS Rate Limit、日/月 Quota、两级 Circuit Breaker、物理并发租约、L1/L2 缓存与 Fallback。
- 元数据一致性快照和热同步、Access Log、Schema Drift、OpenAPI 3.0.3、Prometheus 指标。
- 同一前端站点中的研发管理台和开发者自助门户。

一期边界是**严格只读**：不要为 Data API 执行路径加入 INSERT、UPDATE、DELETE、DDL 或任意写操作。

## 2. 仓库结构与关键配置

```text
data-api/
├── AGENTS.md
├── README.md                         # 快速开始、调用示例、打包部署
├── CONTEXT.md                        # 领域通用语言，术语以此为准
├── docs/
│   ├── architecture.md               # 详细架构、数据模型和请求管道
│   └── adr/                          # ADR-0001 ～ ADR-0008
├── backend/
│   ├── pom.xml                       # Maven 父 POM；Java、依赖和模块版本
│   ├── data-api-common/
│   ├── data-api-domain/
│   ├── data-api-datasource/
│   ├── data-api-governance/
│   ├── data-api-control-plane/
│   ├── data-api-data-plane/
│   └── data-api-assembly/
├── frontend/
│   ├── package.json                  # 根脚本只有 dev / dev:console / build
│   ├── pnpm-workspace.yaml
│   ├── pnpm-lock.yaml
│   ├── packages/shared/
│   └── apps/console/
├── deploy/
│   ├── docker-compose.yml            # 本地 MySQL、Redis、ES、Prometheus
│   ├── prometheus.yml
│   └── sql/001-demo.sql              # MySQL 示例业务表
└── scripts/dev-watch-compile.sh      # 后端 DevTools 增量编译监听器
```

关键构建配置：

- 后端：`backend/pom.xml`，Spring Boot `3.4.4`，Java `17`，项目版本 `0.1.0-SNAPSHOT`。
- 前端：`frontend/package.json`、`frontend/apps/console/package.json`、`frontend/packages/shared/package.json`。
- 前端编译：`frontend/apps/console/tsconfig.json` 开启 `strict` 和 `noEmit`；`vite.config.ts` 配置 `@` 别名、分包和控制面代理。
- 数据库迁移：`backend/data-api-control-plane/src/main/resources/db/migration/V*__*.sql`，目前为 V1、V2。
- 发布描述符：`backend/data-api-assembly/src/main/assembly/package.xml`。
- 仓库没有 Maven Wrapper、根级 `package.json`、前端测试脚本、ESLint/Prettier 配置、Java 格式化插件或已提交的 CI 工作流；不要声称这些工具存在。

## 3. 技术栈与模块职责

### 后端

Maven reactor 实际包含 **7 个子模块**，依赖方向如下：

```text
common
  ↑
domain
  ↑
datasource        governance
  ↑                 ↑
  └──── control-plane / data-plane ────┘
                    ↑
                 assembly
```

- `data-api-common`：`ApiResponse` 响应信封、`ErrorCode` / `BusinessException`、AES-256-GCM、JWT、HMAC、参数校验和 Masking。
- `data-api-domain`：MyBatis-Plus Entity / Mapper、`RuntimeSnapshot`、元数据同步事件。Entity 对应平台 MySQL 表，不承载目标业务数据。
- `data-api-datasource`：Physical Endpoint 指纹、HikariCP / Elasticsearch 低层 `RestClient` 池、元数据采集、SQL AST 审计、MySQL / ES 查询执行和源端取消确认。
- `data-api-governance`：Bucket4j + Redis 限流、Redis Lua 同槽 Quota、Caffeine / Redis 缓存、Resilience4j 正交熔断、Watchdog 物理并发租约和恢复排空。
- `data-api-control-plane`：独立 Spring Boot 服务，默认 `8080`。负责 Console / Portal API、Sa-Token 会话和 RBAC、Flyway、配置与发布、Subscription 审批、受控 Dry-Run、OpenAPI、Schema Drift 和 Access Log 查询。
- `data-api-data-plane`：独立、可水平扩展的 Spring Boot 服务，默认 `8081`。负责冷启动和热同步、M2M 鉴权、版本订阅校验、完整运行时治理与只读查询管道、异步 Access Log 和 Micrometer 指标。
- `data-api-assembly`：不产生应用代码；把两个可执行 JAR、外置配置、前端静态文件、文档和启停脚本组成 `tar.gz` 与解压目录。

主要依赖版本集中在父 POM：MyBatis-Plus、JSqlParser、Elasticsearch RestClient、Bucket4j、Redisson、Resilience4j、Sa-Token、Caffeine、JJWT、Hutool、swagger-core、Lombok。新增或升级依赖时先检查父 POM 和各模块 POM，不要绕过现有版本管理。

### 前端

pnpm Workspace 当前包含两个包：

- `packages/shared`（`@data-api/shared`）：共享类型、Axios 客户端、Element Plus 按需注册和主题 CSS；直接导出 TypeScript 源码，没有独立 build/test 脚本。
- `apps/console`（`@data-api/console`）：Vue 3 + TypeScript + Vite 6 + Vue Router + Pinia + Element Plus + ECharts + Axios。页面按路由懒加载， `@/` 指向 `apps/console/src/`。

当前 UI 组件库是 **Element Plus**。`packages/shared/src/styles/ant-theme.css` 只是沿用文件名的主题样式，不代表使用 Ant Design；个别旧注释或 README 描述与代码不一致时，以实际依赖和组件为准。

`apps/console/src/views/DeveloperPortalView.vue` 复用于 API 市场、应用凭证和版本订阅；`MainLayout.vue`、`router/index.ts` 与 `stores/session.ts` 根据平台角色、Workspace 角色控制菜单和路由。前端控制不是安全边界，后端仍必须校验角色、Workspace 成员资格和 Consumer App 归属。

## 4. 运行时架构与接口分区

### 控制面

- 默认地址：`http://127.0.0.1:8080`。
- 登录与身份：`/console-api/auth/**`；保留 `/portal-api/auth/**` 的 Portal scope 兼容接口。
- 管理接口：`/console-api/v1/**`。
- 自助门户：`/portal-api/v1/**`。
- 平台元数据写入 MySQL；运行时配置变更与连续版本号在同一事务提交，提交后通过 Redis Pub/Sub 广播。
- 只有控制面运行 Flyway，因此启动顺序必须是控制面先于数据面。

### 数据面

- 默认地址：`http://127.0.0.1:8081`。
- 获取 M2M JWT：`POST /oauth/token`。
- 运行时路由：`{GET|POST} /api/{workspaceCode}/{versionTag}/{apiPath}`。
- 冷启动时从 MySQL 一致性快照加载元数据，之后按连续版本应用 Redis Pub/Sub 和 MySQL change log；请求执行不逐次查询平台元数据库。
- 查询目标为已纳管的 MySQL / ES Physical Endpoint；Redis 承担分布式治理状态、缓存、同步通知和节点心跳。
- Readiness 不仅表示进程存活，还依赖元数据快照完成和租约新鲜度。

主要执行顺序见 `RuntimeApiController`：快照租约门禁 → 路由 → JWT/HMAC 与版本级 Subscription → 参数及缓存前 Dataset 白名单 → 五层 QPS → 日/月 Quota 预占 → L1/L2 缓存 → Datasource / Data API 两级熔断 → 物理并发租约和源端执行 → Masking / Fallback → 配额退还和异步日志。调整顺序前必须阅读 ADR-0007、ADR-0008 和现有集成测试。

统一响应使用 `ApiResponse<T>`：成功业务码为字符串 `"0"`，并包含 `requestId`、可选 `data` 和 `page`。错误应使用 `BusinessException` + `ErrorCode` 映射到标准 HTTP 状态，不要在 Controller 中另造响应格式。

## 5. 本地环境与服务启动

### 环境要求

- JDK 17+、Maven 3.9+。
- Node.js 20+、pnpm 10+。
- MySQL 8.0+、Redis 7.x；仅测试 ES 数据源时需要 Elasticsearch 7.10+ 或 8.x。
- Docker Compose 是本地依赖的可选启动方式，不是应用容器化部署方案。

`deploy/docker-compose.yml` 当前启动 MySQL 8.0、Redis 7、**Elasticsearch 7.13.2** 和 Prometheus 2.53.0：

| 服务 | 主机端口 | Compose 默认值 |
| --- | --- | --- |
| MySQL | `13306` | root / root，库 `data_api_platform` |
| Redis | `6379` | 无密码，AOF 开启 |
| Elasticsearch | `9200` | 单节点，安全功能关闭 |
| Prometheus | `9090` | 抓取 `host.docker.internal:8081/actuator/prometheus` |

启动依赖：

```bash
docker compose -f deploy/docker-compose.yml up -d
```

### 必填安全配置

应用启动前显式设置：

```bash
export DATA_API_AES_MASTER_KEY="$(openssl rand -base64 32)"  # 32 字节 Base64
export DATA_API_JWT_SECRET="$(openssl rand -hex 32)"         # 至少 32 字节
```

首次建库时还需临时设置 `DATA_API_INIT_ADMIN_PASSWORD`，至少 8 个字符且不能是 `admin123`；初始化完成后可移除。没有有效初始化密码时，旧默认密码或占位密码的 admin 会被锁定。

常用连接变量为 `DATA_API_MYSQL_HOST`、`DATA_API_MYSQL_PORT`、`DATA_API_MYSQL_DB`、`DATA_API_MYSQL_USER`、`DATA_API_MYSQL_PASSWORD`、`DATA_API_REDIS_HOST`、`DATA_API_REDIS_PORT`、`DATA_API_REDIS_PASSWORD`、`DATA_API_REDIS_DB`。本地默认连接 `127.0.0.1:13306` 和 `127.0.0.1:6379`。`DATA_API_GATEWAY_PUBLIC_BASE_URL` 控制门户示例中的数据面公开地址，生产环境必须改成真实地址。

不要把真实密钥、密码、Token 或凭证密文写入源码、文档、日志和提交。测试资源中的固定 AES/JWT 值只能用于测试。

### 后端热更新

首次先安装内部模块：

```bash
mvn -f backend/pom.xml install -DskipTests
```

分别启动两个服务：

```bash
mvn -f backend/pom.xml -pl data-api-control-plane spring-boot:run \
  -Dspring-boot.run.profiles=dev

mvn -f backend/pom.xml -pl data-api-data-plane spring-boot:run \
  -Dspring-boot.run.profiles=dev
```

需要自动增量编译时，在仓库根目录另开终端运行：

```bash
./scripts/dev-watch-compile.sh
```

也可修改后手动执行 `mvn -f backend/pom.xml compile`。`dev` Profile 只调整 DevTools 和连接池，不提供安全密钥或生产默认密码。默认端口可分别用 `CONTROL_PLANE_PORT`、`DATA_PLANE_PORT` 覆盖。

### 前端

```bash
pnpm --dir frontend install
pnpm --dir frontend dev
```

开发服务器端口为 `5173`，Vite 把 `/console-api` 和 `/portal-api` 代理到控制面 `8080`。控制面换端口时：

```bash
CONTROL_PLANE_PORT=18080 pnpm --dir frontend dev
```

## 6. 构建、测试与验证命令

所有命令默认从仓库根目录执行。

### 后端

```bash
# 编译全部 7 个模块，不运行测试
mvn -f backend/pom.xml -DskipTests compile

# 不依赖 MySQL / Redis / ES 的现有单元测试子集
mvn -f backend/pom.xml -pl data-api-common,data-api-datasource -am test

# 完整测试：仅在一次性本地依赖和测试数据库上执行
mvn -f backend/pom.xml test

# 修改单个模块及其依赖时，使用 -am，避免本地仓库旧内部 JAR 干扰
mvn -f backend/pom.xml -pl data-api-governance -am test
```

最后一条 governance 命令仍包含真实 Redis/MySQL 故障注入测试，不属于纯单元测试。

### 前端

```bash
# 安装并校验 lockfile
pnpm --dir frontend install --frozen-lockfile

# 实际执行 vue-tsc --noEmit，然后 Vite 生产构建
pnpm --dir frontend build

# 预览 console 的生产构建
pnpm --dir frontend --filter @data-api/console preview
```

当前没有前端单元测试、E2E 测试或 lint 命令；`build` 是已配置的 TypeScript 严格检查和生产构建入口。不要编造 `pnpm test` / `pnpm lint` 的通过结果。

### 测试策略和注意事项

- 测试使用 JUnit 5、AssertJ、Spring Boot Test、Mockito；后端测试放在各模块 `src/test/java`。
- `SecurityPrimitivesTest`、`SqlSecurityAuditorTest`、`MySqlExecutionTrackerTest` 可在无中间件环境运行。
- `M1ControlPlaneIntegrationTest`、`M1DataPlaneIntegrationTest`、`M3ObservabilityAndDriftTest`、`VersionLifecycleTest`、`SecurityAndGovernanceHardeningTest` 会启动 Spring 上下文并使用真实 MySQL / Redis，部分还需要 ES。
- `M2GovernanceFaultInjectionTest` 使用真实 Redis / MySQL 做配额、并发、超时、故障与恢复场景；`SoftQuotaFallbackTest` 用不可用的 Redis stub 验证本地 SOFT Quota 降级，不需要真实中间件。
- 集成测试不是 Testcontainers：不会自动创建或销毁隔离环境。测试会创建/清空表、插入平台元数据、操作 Redis Key、模拟 Redis 故障，并依赖默认 Workspace/admin 及部分预置数据；完整数据面流程还假设已有 MySQL Datasource。
- **禁止对生产或共享开发数据库/Redis 运行完整测试。** 优先使用 Compose 新建的一次性环境，并避免并行运行会共享这些状态的测试。
- 修改安全、同步、配额、缓存、熔断或并发代码时，除了编译，还要运行对应故障注入和端到端测试；单纯 Context 启动或 import 成功不能证明行为正确。

## 7. 代码组织与风格约定

### Java / Spring

- 包名采用 `com.dataapi.<module>.<layer>`，例如 `controlplane.web`、`controlplane.service`、`domain.entity`、`domain.mapper`、`datasource.executor`、`governance.quota`。
- 使用 4 空格缩进和 UTF-8；遵循相邻文件的导入、命名和异常处理风格。仓库没有自动格式化器，不要引入大范围无关重排。
- 现有代码广泛使用 Lombok：Entity 常用 `@Data`，DTO/快照常用 `@Builder` / `@Getter`，Spring 组件常用 `@RequiredArgsConstructor` 构造器注入，日志使用 `@Slf4j`。新增字段时检查 Lombok 构造器、Builder 和不可变快照是否都要同步调整。
- MyBatis-Plus Entity 使用 `@TableName`、`@TableId(type = IdType.AUTO)`，逻辑删除字段使用 `@TableLogic`；Mapper 位于 `domain.mapper` 并由两个 Application 的 `@MapperScan` 扫描。
- 数据库下划线列自动映射 camelCase。大量配置列以 JSON `String` 存在 Entity 中，由 `ObjectMapper` 转为运行时模型；修改 JSON 结构时同时检查读写两端、默认值、前端类型和测试夹具。
- 业务表通常包含 `created_by`、`created_at`、`updated_at`、`deleted`；同步流水和 Access Log 有特殊约束，不要盲目套用普通 Entity 规则。
- 新表结构通过控制面 `db/migration` 的下一个 Flyway 版本添加；不要修改已经部署的迁移来替代增量迁移。
- 控制面业务逻辑主要放在 `service`，HTTP 入口放在 `web`；数据面同步、鉴权、可观测性分别放在 `sync`、`auth`、`observability`。跨模块能力应放入拥有该职责的库模块，不要让 common 反向依赖上层模块。

### Vue / TypeScript

- 遵循现有 2 空格缩进、单引号、无分号、strict TypeScript 和 Vue SFC 风格。
- Console 内部使用 `@/`；共享类型、HTTP 和组件注册通过 `@data-api/shared` 的导出路径引用，不要绕过 package exports 深链到源码。
- Console / Portal 请求复用 shared 的 `createApiClient`，它会附加 Bearer Token、处理统一业务错误、401 和账号切换后的旧响应。Console Token 的 localStorage key 是 `data_api_console_token`。
- 新页面放入 `views`，在 `router/index.ts` 配置懒加载和角色元数据，同时更新菜单与 session 权限判断；权限变化必须补后端校验。
- 构建可能出现 Vite 大 chunk 警告；除非任务就是优化分包，不要把已有警告当作构建失败或顺手大改。

### 文档与术语

- 新文档和说明使用中文，保留 Workspace、Physical Endpoint、Datasource、Dataset、Data API、API Version、Consumer App、App Credential、Subscription、Rate Limit、Quota 等标准术语。
- 改领域含义时同步 `CONTEXT.md`；改架构决策时更新 `docs/architecture.md` 和相关 ADR，不要让代码、README、AGENTS.md 长期描述不同行为。
- ADR 是决策记录，个别早期 ADR 的数字或术语可能落后于当前实现（例如早期四层限流描述）；当前请求行为以代码、最新架构文档和测试共同确认。

## 8. 必须保持的领域与安全约束

1. **只读和参数化**：MySQL 只允许单条 SELECT，执行 JSqlParser AST 审计和 Dataset 白名单；默认库表使用 `table`，同一 Physical Endpoint 内跨库表必须逐项授权为 `schema.table`，系统 Schema、未授权跨库及跨实例 JOIN 仍禁止；WIZARD 仅支持默认库单表，跨库查询必须使用 TEMPLATE。禁止 `${}` 直拼，使用 `#{}` 预编译参数。ES 保持结构化 DSL 校验和 script/painless 拦截。
2. **ES 多版本兼容**：执行适配器使用低层 RestClient 支持 ES 7.10+ / 8.x；不要未经兼容性验证就换成只面向 ES 8 的强类型客户端。
3. **不可变契约**：首次发布后 Data API 的 Workspace、HTTP method、path 冻结；API Version 发布后执行契约和 Datasource 绑定不可变。
4. **Datasource 数据范围冻结**：被已发布、已废弃或可恢复下线版本引用后，禁止原地切 Physical Endpoint、切数据库或扩大白名单。收紧白名单允许，但必须推进 `policyEpoch` 并使相关 L1/L2/陈旧缓存不可达；扩大范围应新建 Datasource、发布新版本并重新授权。
5. **缓存不能绕过授权**：Dataset 白名单检查发生在缓存读取之前，缓存 Key / Epoch 变化不能破坏该顺序。
6. **版本级授权**：Subscription 严格绑定 API Version，v1 授权绝不自动覆盖 v2。JWT 中的 `credId` 仍需对快照内实时凭证状态做校验；HMAC 防重放窗口和 Nonce 过期语义不能缩短。
7. **配额语义**：五层 QPS 全部通过后才原子预占日+月 Quota；相关 Redis Key 必须共享 `{subId}` hash tag。429 不扣配额；5xx 和配置的降级路径按 `requestId` 幂等退还。Quota 是访问治理，不是财务计费账本。
8. **故障归属**：Datasource 熔断器只统计基础设施/连通性故障，不统计慢调用；Data API 熔断器统计单接口查询错误、超时和慢调用，并排除基础设施故障和并发拒绝。
9. **物理并发硬顶**：同一 Physical Endpoint 跨 Workspace、数据面副本和控制面 Dry-Run 共享预算。源端查询或取消尚未确认结束时不得提前归还租约；Redis 不可用或拓扑变化时必须遵循 fail-closed / drain 语义，不能为了可用性静默绕过硬顶。
10. **连续同步水位**：`metadata_change_log.version` 由事务内行锁分配，不能改成会留下回滚空洞的普通 AUTO_INCREMENT；数据面不能跳号应用事件，只有完成有序应用后才续租和 Ready。
11. **敏感数据保护**：Datasource 密码和 App Credential secret 使用 AES-256-GCM；Dry-Run 必须经过完整 Masking，不能返回原始明文。日志和异常中不得泄露密码、AppSecret、JWT、签名、AES 主密钥或完整敏感行数据。
12. **鉴权最终在后端**：菜单隐藏和 Vue Router guard 只是体验层；所有 Console / Portal / Data Plane 入口必须保留服务端 scope、RBAC、Workspace 和资源归属校验。
13. **模板动态 SQL 白名单**：MyBatis 模板只允许只读标签（`if` / `choose` / `where` / `trim` / `foreach`），`test` / `collection` 表达式必须经过 `SqlTemplateGuard` 校验；禁止 `@` 静态调用、`new`、`<bind>`、`<sql>` / `<include>`、`${}` 和非白名单方法。校验必须覆盖 XML 解析后的文本节点与属性值（实体编码不能绕过），发布期审计使用同一套静态渲染逻辑并覆盖 `<choose>` 的全部分支，不要退回正则删标签。

## 9. 打包与部署

### 构建发布包

必须先构建前端，再执行 Maven package，因为 assembly 直接收集 `frontend/apps/console/dist`：

```bash
pnpm --dir frontend build
mvn -f backend/pom.xml package -DskipTests
```

产物：

```text
backend/data-api-assembly/target/data-api-platform-0.1.0-SNAPSHOT.tar.gz
```

发布目录包含：

- `lib/`：控制面和数据面可执行 JAR。
- `conf/`：两份外置 Spring 配置与 `nginx-example.conf`。
- `ui/console/`：统一前端静态文件。
- `bin/`：`env.sh`、单服务脚本和 `start-all.sh` / `stop-all.sh` / `status-all.sh`。
- `logs/`、`run/`：运行时创建。

修改前端构建路径、模块名、版本、配置文件或脚本时，要同步检查 assembly 描述符，不能只验证 JAR 编译。

### 启停与反向代理

```bash
tar -xzf data-api-platform-0.1.0-SNAPSHOT.tar.gz
cd data-api-platform-0.1.0-SNAPSHOT

export DATA_API_AES_MASTER_KEY="<32-byte-base64-key>"
export DATA_API_JWT_SECRET="<at-least-32-byte-secret>"
export DATA_API_MYSQL_PASSWORD="<mysql-password>"

./bin/start-all.sh
./bin/status-all.sh
./bin/stop-all.sh
```

- `start-all.sh` 先控制面、后数据面；单服务脚本支持 `start|stop|restart|status`。
- 启停脚本校验外部安全密钥、PID 与 JAR 路径、端口和健康探针。停止顺序为先数据面、后控制面。
- Nginx 示例把静态站点和 `/console-api/`、`/portal-api/` 指向控制面，把 `/api/`、`/oauth/token` 指向数据面；SPA fallback 为 `/index.html`。
- 两个服务启用 `/actuator/health` 和 `/actuator/health/readiness` 探针；Prometheus 抓取数据面 `/actuator/prometheus`。
- ADR-0007 明确记录：Redis 拓扑 fencing 已做故障注入模拟，但不等于真实 Redis Cluster failover 的线性一致性认证；部署设计不要夸大这一保证。

## 10. 修改完成前的检查清单

- 变更放在正确模块，未引入反向依赖或重复已有能力。
- 遵循 `CONTEXT.md` 术语及不可变、只读、安全、同步和治理约束。
- 配置、Entity、JSON 模型、前端类型、数据库迁移和文档已按影响范围同步。
- 后端至少通过相关模块的 `mvn ... -am test`；涉及真实治理行为时运行对应集成/故障注入测试。
- 前端通过 `pnpm --dir frontend build`，没有仅靠 Vite 转译代替 `vue-tsc`。
- 发布结构受影响时，先构建前端再验证 assembly，而不是只执行 `compile`。
- 未把密钥、真实凭证、测试运行日志、临时文件或无关格式化改动带入提交。
