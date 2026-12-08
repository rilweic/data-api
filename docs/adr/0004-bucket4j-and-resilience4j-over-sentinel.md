---
status: accepted
---

# Use Bucket4j (Redis) and Resilience4j Over Alibaba Sentinel

We implement distributed four-tier rate limiting and long-period quotas with `Bucket4j` (`bucket4j-redis` using atomic Redis+Lua token buckets, with local fail-safe fallback) and per-datasource/per-API circuit breaking, bulkhead isolation, and timeouts with `Resilience4j`. Configuration changes propagate from the Control Plane to stateless Data Plane nodes via Redis Pub/Sub events with periodic version reconciliation.

## Considered Options

- **Alibaba Sentinel + Nacos**: Well-known in the Chinese Java ecosystem, but cluster flow control requires operating a separate Token Server, and its rule model does not cleanly fit our Subscription-level multi-tier quota model without heavy adaptation or maintaining a second admin console.
- **Bucket4j + Resilience4j (Chosen)**: Embeds cleanly into our own Control Plane UI and domain model, requires no extra governance servers beyond Redis, and uses battle-tested libraries instead of hand-written Lua scripts or custom state machines.
