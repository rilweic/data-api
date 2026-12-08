---
status: accepted
---

# Orthogonal Circuit-Breaker Fault Ownership and Strict Physical Concurrency Ceilings

We decouple fault ownership cleanly between the two Resilience4j circuit-breaker layers and enforce strict cluster-wide concurrency ceilings at the `Physical Endpoint` level.

## Key Decisions

1. **Outer `Datasource` CircuitBreaker (Infrastructure Only, No Slow-Call Detection)**: The outer `Datasource` breaker records **only infrastructure/connectivity failures** (pool exhaustion, connect timeout, network reset, ES 502/503/429) and **disables slow-call rate detection** while ignoring per-query `QueryTimeoutException` and SQL/DSL errors. A heavy report API that runs slowly—even when succeeding—never trips healthy point-lookup APIs sharing the same database.
2. **Inner `Data API` CircuitBreaker (Query Faults & Slow Calls Only)**: The inner `Data API` breaker records per-API query timeouts, execution errors, and slow calls, and **explicitly ignores all underlying infrastructure/connectivity exceptions** as well as concurrency-lease/bulkhead rejections so transient database blips do not pollute individual API failure windows.
3. **Strict `Physical Endpoint` Hard Concurrency Ceiling & Origin Termination Confirmation**:
   - Configured concurrency budgets are strict cluster-wide ceilings shared across all Workspaces pointing to the same physical store (including Control Plane Dry-Run under a dedicated sub-cap). When Redis is unavailable, all new origin queries fail closed (`503 CONCURRENCY_LEASE_UNAVAILABLE`); only allowed L1 local cache hits or `STATIC_JSON` fallbacks continue serving.
   - **Watchdog Renewal & Origin-Confirmed Release**: A worker-thread watchdog renews the Redis lease TTL while the underlying query or cancellation is still active, so a query outliving the initial TTL never prematurely returns its slot. Leases are released in the worker's `finally` only after origin termination is confirmed—using MySQL `SET SESSION MAX_EXECUTION_TIME` + `Statement.cancel()` / `KILL QUERY <conn_id>` verification, and Elasticsearch `X-Opaque-Id` task cancel + `GET /_tasks/{task_id}` completion confirmation (acknowledging ES cancellation is cooperative).
   - **Unconfirmed In-Flight & Redis Recovery Quarantine**: If origin termination cannot be confirmed or Redis recovers (e.g., `run_id` change / reconnect after outage) while nodes still hold active or unconfirmed queries, the `Physical Endpoint` enters drain quarantine (`503 ENDPOINT_DRAINING`) pausing new origin queries until all nodes drain active/unconfirmed queries or the provable origin execution ceiling elapses.
   - **Redis Master-Failover Topology Fencing**: Standalone `master_replid` or the sorted Redis Cluster master-ID set is compared with a same-slot topology key during admission. A topology change atomically rotates the endpoint epoch and arms drain before slot acquisition; admission also re-checks topology before starting origin work. Topology lookup failure rejects new origin work.
   - **Asynchronous Replication Boundary**: Topology fencing is a recovery guard, not a linearizability proof. Redis asynchronous failover can still acknowledge then lose writes, and a theoretical race remains between topology lookup and Lua execution. The test suite simulates retained epochs plus lost slots, but does not claim a real Cluster failover certification. A strict zero-overrun requirement needs synchronous replication or an independent strongly consistent lease/arbitration system.
