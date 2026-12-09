# Data API Platform

企业级数据服务平台，将多类型底层数据源中的数据以只读 REST API 形式安全、可控、高可用地对外开放。

## Language

### 组织与数据资产

**Workspace**:
团队或业务域的资源隔离边界，归属并管理其下的 Datasource 与 Data API。
_Avoid_: Project, Tenant, Namespace, 项目空间

**Physical Endpoint**:
底层真实存在的 MySQL 实例或 Elasticsearch 集群节点组，用于跨 Workspace 归并识别同一物理存储并施加全局并发与访问频率保护上限。
_Avoid_: Host, Server, Physical DB, Storage Cluster

**Datasource**:
归属于某个 Workspace 的逻辑数据源配置，指向特定的 Physical Endpoint，并界定本空间使用的访问账号、允许查询的 Dataset 白名单及逻辑预算。
_Avoid_: Database, Connection, Cluster, DB

**Dataset**:
Datasource 中可被查询的具体结构单元——在 MySQL 中对应表或视图（默认库使用 `table`，同实例跨库授权使用 `schema.table`），在 Elasticsearch 中对应索引或别名。
_Avoid_: Table, Index, Data Asset, Schema Object, 库表

### 接口与数据治理

**Data API**:
基于 Datasource 定义并对外暴露的只读 REST 接口契约，拥有独立的访问路径、入参规范与出参结构。
_Avoid_: Interface, Endpoint, Service, Query API

**API Version**:
Data API 的不可变版本快照，冻结其绑定的 Datasource、查询定义、入出参契约与脱敏规则，拥有独立生命周期状态（草稿、已发布、已废弃、已下线）。
_Avoid_: Revision, Release, Snapshot

**Query Template**:
带有动态条件分支与参数占位符的原生查询定义，用于在单 Dataset 可视化向导之外表达复杂查询。
_Avoid_: Query Script, SQL Script, Raw Query

**Masking Rule**:
作用于 Data API 响应输出字段的敏感数据脱敏规则（如掩码处理），用于在数据返回调用方前保护隐私字段。
_Avoid_: Redaction, Obfuscation, Encryption

### 调用方与授权

**Consumer App**:
在开发者自助门户注册的机器对机器（M2M）调用方应用身份，持有访问凭证以调用已授权的 Data API。
_Avoid_: Client, Caller, User, Account, 第三方系统

**App Credential**:
归属于 Consumer App 的访问密钥对，支持多组并存以实现无感密钥轮换，用于校验接口调用身份。
_Avoid_: API Key, Secret Key, Token

**Subscription**:
授予某个 Consumer App 访问特定 API Version 的版本级授权契约，包含审批状态、专属配额及配额刚性级别（软上限或硬上限），不自动覆盖未来的新版本。
_Avoid_: Binding, Grant, Permission, License

### 流量治理与可观测性

**Rate Limit**:
控制瞬时请求速率或集群总并发数的保护规则，可作用于 Physical Endpoint、Datasource、Data API、Consumer App 或 Subscription。
_Avoid_: Throttling, Flow Control, 频率限制, Quota

**Quota**:
授予某个 Subscription 在长周期（如按日或按月）内允许消耗的有效数据交付次数上限；用于资源访问管控（非正式财务计费），区分故障期允许近似放行的软上限与严格拒单的硬上限。
_Avoid_: Limit, Allowance, Rate Limit

**Circuit Breaker Policy**:
正交分工的故障隔离规则——Datasource 级仅隔离底层基础设施与连通性故障（不统计慢调用），Data API 级仅隔离单接口查询执行异常与慢调用。
_Avoid_: Fuse, Degradation Rule

**Fallback Policy**:
熔断生效时的兜底响应规则，决定向调用方直接返回错误、预设静态默认值或已缓存的陈旧结果。
_Avoid_: Downgrade, Default Response

**Access Log**:
单次 Data API 外部请求的审计与追踪记录，关联调用方、接口版本、耗时、响应状态及限流熔断命中结果。
_Avoid_: Request Log, Audit Trail, Invocation Record
