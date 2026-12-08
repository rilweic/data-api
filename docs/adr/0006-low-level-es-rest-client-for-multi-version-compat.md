---
status: accepted
---

# Use Low-Level Elasticsearch RestClient for Multi-Version Compatibility

The Data Plane executes Elasticsearch queries and reads index mappings through the low-level HTTP `RestClient` rather than the strongly typed `co.elastic.clients:elasticsearch-java` client. Because both our visual wizard and native Query Template modes produce raw JSON DSL payloads, a thin low-level wrapper avoids heavy POJO serialization overhead and cleanly supports both Elasticsearch 7.x (7.10+) and 8.x clusters without client/server version lock-in.

## Consequences

- Do not "upgrade" the execution adapter to the typed ES 8 Java client without verifying ES 7.x compatibility and dynamic JSON template execution requirements.
