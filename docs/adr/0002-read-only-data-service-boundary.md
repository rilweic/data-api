---
status: accepted
---

# Restrict Data APIs to Read-Only Queries

Phase 1 Data APIs are strictly read-only (`SELECT` / search queries); write operations (`INSERT`, `UPDATE`, `DELETE`) are explicitly excluded from the platform boundary. Exposing arbitrary database tables for mutation introduces cross-table consistency, distributed transaction, audit, and accidental bulk-write risks that conflict with an enterprise read-serving gateway.

## Consequences

- Execution engine, SQL AST validation, and ES DSL validation enforce read-only invariants by default.
- Response caching, stale-cache fallback, and idempotent retries can be applied safely without write-invalidation complexity.
- MySQL `TEMPLATE` queries may join tables from multiple Databases on the same Physical Endpoint. Unqualified tables belong to the Datasource default Database; every cross-Database table requires an exact `schema.table` entry in `allowed_datasets`. System schemas, unqualified grants that do not match a qualified reference, and cross-instance joins remain forbidden. Metadata discovery, Schema Drift, `referencedDatasets`, and pre-cache authorization use the same qualified identifiers.
