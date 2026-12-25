# Kafka deployment events

ReleaseLens writes a deployment and its outbox entry in the same PostgreSQL transaction. The API acknowledges the committed deployment. A background publisher reads pending entries, publishes them to Kafka, and records the broker acknowledgement in PostgreSQL. Both GitHub ingestion paths use this flow.

```mermaid
flowchart LR
    GitHub[GitHub webhook or Actions] --> API[ReleaseLens API]
    API -->|One transaction| DB[(Deployments and outbox)]
    DB -->|Pending entries| Publisher[Outbox publisher]
    Publisher -->|Deployment recorded event| Kafka[(Kafka)]
    Publisher -->|Record broker acknowledgement| DB
```

| Location | Role |
| --- | --- |
| [Deployment intake](../backend/src/main/java/dev/releaselens/deployments/DeploymentHistory.java) | Stores the deployment and enqueues one event per accepted deployment |
| [Outbox migration](../backend/src/main/resources/db/migration/V3__deployment_outbox.sql) | Stores pending entries and publication timestamps |
| [Event publisher](../backend/src/main/java/dev/releaselens/deployments/DeploymentEventPublisher.java) | Locks work, waits for Kafka acknowledgement, and retries pending entries |
| [Kafka Compose file](../compose.kafka.yaml) | Runs one KRaft broker and initializes the deployment topic |

## Start Kafka locally

From the repository root, start the API and its integrations using the credentials described in the [README](../README.md).

```sh
RELEASELENS_KAFKA_ENABLED=true docker compose \
  -f compose.yaml -f compose.observability.yaml -f compose.kafka.yaml up -d --build
```

The Compose API connects to `kafka:29092`. Host clients connect to `127.0.0.1:9092` by default. Use `KAFKA_HOST_PORT` to change the published port. The broker's persistent data lives in the `kafka-data` volume. The local deployment topic uses three partitions and a replication factor of one. [Apache Kafka Docker guide](https://kafka.apache.org/42/getting-started/docker/)

For a native API process, start the broker and topic initializer with `docker compose -f compose.kafka.yaml up -d`. Export `RELEASELENS_KAFKA_ENABLED=true` before starting the API. If the broker uses another address, set `SPRING_KAFKA_BOOTSTRAP_SERVERS` to that address. [Spring Boot Kafka configuration](https://docs.spring.io/spring-boot/4.1/reference/messaging/kafka.html)

## Event contract

| Item | Value |
| --- | --- |
| Default topic | `releaselens.deployments.v1` |
| Key | `projectId/serviceKey/environmentKey` |
| Value | UTF-8 JSON |
| Event type and schema version | `deployment.recorded`, version `1` |
| Event ID | Immutable deployment UUID, also found at `deployment.id` |
| Event time | `occurredAt`, the time ReleaseLens recorded the deployment |
| Deployment fields | Project ID, service and environment keys, provider, external deployment ID, version, commit SHA, rollout time, and receipt time |

The producer provides at-least-once delivery. A process failure after Kafka acknowledges the record and before PostgreSQL records publication can cause a repeat delivery. Consumers should deduplicate using `eventId` and compare deployment timestamps for rollout order. The publisher uses PostgreSQL row locks to let multiple API instances drain the same outbox. [PostgreSQL locking clauses](https://www.postgresql.org/docs/16/sql-select.html#SQL-FOR-UPDATE-SHARE)

Replay of the same ingestion request reuses the deployment and its outbox entry. This API version queues new deployments even when the publisher is disabled. Deployments recorded before outbox support require an explicit backfill to appear in Kafka.

After recording a deployment, read the event with the broker's console consumer.

```sh
docker compose -f compose.yaml -f compose.observability.yaml -f compose.kafka.yaml exec kafka \
  /opt/kafka/bin/kafka-console-consumer.sh \
  --bootstrap-server kafka:29092 \
  --topic "${RELEASELENS_DEPLOYMENTS_TOPIC:-releaselens.deployments.v1}" --from-beginning \
  --formatter-property print.key=true
```
