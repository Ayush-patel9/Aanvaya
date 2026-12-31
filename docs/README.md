# Aanvaya Documentation

Use this index to navigate architecture, security, scalability, reliability, and operator guides for Aanvaya.

## Core Architecture & Structure

| Guide | Purpose |
| --- | --- |
| [Repository architecture](ARCHITECTURE.md) | Directory tree, Java package map, Flyway migrations (`V1`–`V15`), and Compose overlay matrix |
| [System design (HLD)](HLD.md) | Service boundaries, data ownership, and deployment intake design |
| [Release packages](RELEASES.md) | Published JARs, source builds, and tag workflow |
| [Implementation plan](IMPLEMENTATION_PLAN.md) | Milestone checklist of shipped and remaining capabilities |

## Production Readiness

| Guide | Purpose |
| --- | --- |
| [Security guide](SECURITY.md) | Argon2id passwords, server-managed API keys, RBAC matrix, token rotation & secret handling, rate limiting, secure cookies, and CSRF |
| [Scalability guide](SCALABILITY.md) | Horizontal scaling, stateless servers, Envoy load balancing, durable background job queue, circuit breakers, and idempotency keys |
| [Reliability guide](RELIABILITY.md) | Automated PostgreSQL backups & restore, structured JSON logging, API timeouts, auto-rollbacks, p95 monitoring, alerts, and integration tests |

## Integrations & Operations

| Guide | Purpose |
| --- | --- |
| [GitHub and observability](INTEGRATIONS.md) | Webhooks, CI deployment reporting, metrics authentication, OpenTelemetry, and Envoy Brotli edge |
| [Kafka event contract](KAFKA.md) | Outbox delivery, partitioning, replay behavior, and schema fields |
| [Investigation pipeline](PIPELINE.md) | Evidence workers, regression analysis, RCA ranking, knowledge graph, and LangGraph briefs |
| [Pipeline acceptance](PIPELINE-ACCEPTANCE.md) | Automated coverage, failure cases, and staging acceptance |
| [Phase 1 pilot](PHASE_1_PILOT.md) | Instrumented workload, telemetry preflight, and evaluation scoring |
| [Maintainer guide](../CONTRIBUTING.md) | Local verification checks and protected-branch PR workflow |
