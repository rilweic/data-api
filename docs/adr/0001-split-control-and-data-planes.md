---
status: accepted
---

# Split Control Plane and Data Plane Services

We split the platform into two independently deployable Spring Boot services inside a single multi-module repository: a Control Plane (`control-plane`) for admin operations, developer portal, metadata authoring, and approvals, and a stateless Data Plane (`data-plane`) for runtime API execution, auth, caching, rate limiting, and circuit breaking. Published API versions, subscriptions, and traffic policies are hot-synced from the Control Plane to the Data Plane via event broadcast (with periodic version reconciliation as a fallback).

## Considered Options

- **Modular Monolith**: Simpler deployment and zero metadata sync lag, but admin/portal workloads share JVM resources and failure domains with high-concurrency production API traffic, and scaling cannot be tuned independently.
- **Physical Split (Chosen)**: Isolates runtime blast radius and lets the Data Plane scale horizontally on demand, at the cost of maintaining a versioned metadata hot-sync mechanism.
