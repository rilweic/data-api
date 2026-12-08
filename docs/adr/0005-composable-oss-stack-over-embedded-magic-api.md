---
status: accepted
---

# Assemble Composable OSS Libraries Over Embedding magic-api or an External Gateway

Instead of embedding `magic-api` as the execution kernel or splitting traffic governance into an external gateway (such as Apache APISIX or Spring Cloud Gateway), we compose mature Java OSS libraries (`Orange` / MyBatis `XMLLanguageDriver` for dynamic SQL, `JSqlParser` for read-only AST auditing, `HikariCP` / `dynamic-datasource`, `Bucket4j`, `Resilience4j`, `Sa-Token`, `Hutool`, `swagger-core`) underneath a thin custom domain orchestration layer.

## Considered Options

- **Embed `magic-api` 2.2.x**: Provides fast dynamic routing and Turing-complete `magic-script`, but its script-first IDE and internal resource model conflict with strict read-only security invariants (preventing arbitrary script execution/writes), multi-workspace isolation, concurrent API versions, and visual Elasticsearch wizards.
- **External API Gateway (APISIX / Spring Cloud Gateway) + Query Engine**: Strong gateway primitives, but introduces cross-system metadata synchronization and non-Java operational dependencies (OpenResty/etcd for APISIX).
- **Composable OSS Stack (Chosen)**: Avoids reinventing low-level engines while keeping full control over enterprise domain boundaries, security guardrails, and a unified Java 17 / Spring Boot 3 stack.
