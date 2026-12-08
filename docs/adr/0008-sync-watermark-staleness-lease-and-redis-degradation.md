---
status: accepted
---

# Transactional Gap-Free Sync Watermark, Cold-Start Bootstrap, and Governance Quota Contracts

To guarantee bounded credential revocation SLAs without watermark stalls or cold-start races, and unambiguous failure semantics during Redis outages or cluster deployments, Data Plane synchronization and quota enforcement follow explicit consistency contracts.

## Key Decisions

1. **Transactional Sequence Lock Over `AUTO_INCREMENT`**: Control Plane allocates `metadata_change_log.version` by locking a single-row `metadata_sync_sequence` table with `SELECT ... FOR UPDATE` inside the same database transaction as the mutation and change-log insert. Unlike non-transactional `AUTO_INCREMENT` (which leaves permanent version holes on rollback and stalls strict contiguous consumers), row-locked allocation guarantees gap-free committed sequences under rollbacks and concurrent commits.
2. **Consistent-Snapshot Cold-Start Bootstrap**: Newly launched Data Plane nodes stay `Readiness = DOWN` while opening a single `REPEATABLE READ` (`WITH CONSISTENT SNAPSHOT`) read-only transaction to load `metadata_sync_sequence.current_version` together with the full metadata snapshot, then subscribe to Redis Pub/Sub (buffering events), synchronously catch up any `metadata_change_log` entries above `snapshotVersion`, apply buffered events in order, and only then flip `Readiness = UP`.
3. **Apply-Before-Renew Lease & Revocation SLA**: Data Plane advances its local watermark only on contiguous versions (`event.version == localVersion + 1`, triggering immediate log catch-up on any gap) and updates `lastAppliedVerifiedAt` **only after successfully applying all committed changes in order**. With 10s reconciliation and a 60s max staleness lease (marking Readiness DOWN and failing closed with `503`), revocation SLA is `normal < 1s + applyTime`, `missed Pub/Sub <= 10s + applyTime`, and `total partition <= 60s`. Issued JWTs embed `credId` and are validated against live `App Credential` status in the local snapshot.
4. **Full-Window HMAC Nonce Expiry**: Because HMAC allows `±300s` clock skew, a clock-ahead request remains valid for up to ~600s. Nonces expire at `requestTimestamp + 305s` via atomic Redis `SET ... NX EXAT` and matching per-entry Caffeine `Expiry` during local fallback.
5. **Access-Governance Quota with Same-Slot Redis Cluster Keys**: Daily and monthly quotas live exclusively in `subscription` (single source of truth) and serve access governance rather than formal financial billing. All three keys in the atomic day+month reserve and `requestId`-idempotent refund Lua scripts share the Redis Cluster hash tag `{subId}` (`quota:{subId}:day:{yyyyMMdd}`, `quota:{subId}:month:{yyyyMM}`, `quota:{subId}:res:{requestId}`). If a Data Plane process crashes between reservation and completion, the single reservation is retained.
