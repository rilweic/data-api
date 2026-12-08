---
status: accepted
---

# Dual-Mode Native Query Authoring for MySQL and Elasticsearch

Each supported datasource type exposes two authoring modes: a visual wizard over a single Dataset (table/view or index/alias) that generates native queries automatically, and a parameterized native Query Template (dynamic SQL for MySQL, structured Query DSL for Elasticsearch). We deliberately avoid forcing a single unified query language or ES SQL across heterogeneous engines.

## Considered Options

- **Elasticsearch SQL / Unified SQL Layer (e.g., Calcite)**: Presents one syntax to authors, but severely restricts Elasticsearch full-text scoring, nested queries, and complex aggregations, and introduces license or translation-bug constraints.
- **Platform-Proprietary Unified DSL**: Adds high learning cost for engineers who already know SQL and ES DSL, while still leaking engine-specific semantics.
- **Dual-Mode Native Authoring (Chosen)**: Keeps simple single-Dataset APIs zero-code while preserving full native capabilities for MySQL joins/aggregations and Elasticsearch search/aggregations.
