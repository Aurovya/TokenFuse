# Sentinel

**Sentinel helps logistics teams notify buyers about shipment delays and track whether the SMS provider accepted each message.**

[![Java](https://img.shields.io/badge/Java-17%20%2F%2021-ED8B00?logo=openjdk&logoColor=white)](https://openjdk.org/)
[![Spring Boot](https://img.shields.io/badge/Spring%20Boot-2.7-6DB33F?logo=springboot&logoColor=white)](https://spring.io/projects/spring-boot)
[![Spring Cloud](https://img.shields.io/badge/Spring%20Cloud-2021-6DB33F)](https://spring.io/projects/spring-cloud)
[![Kafka](https://img.shields.io/badge/Kafka-2.6-231F20?logo=apachekafka)](https://kafka.apache.org/)
[![Redis](https://img.shields.io/badge/Redis-6-DC382D?logo=redis&logoColor=white)](https://redis.io/)

Follow a single order through a Spring Cloud gateway and four services. The local demo lets you sign in, query orders, generate a notification draft and send a templated SMS to a simulated provider. You can run it without a model API key.

[Architecture](#architecture) · [Quick start](#quick-start) · [Try the API](#try-the-api) · [Tests and local development](#tests-and-local-development)

## Architecture

The [Vue console](frontend-vue/) sends `/api/` requests through [Nginx](frontend-vue/nginx.conf). API clients can call the gateway directly. Both paths use the same [gateway routes](gateway/src/main/resources/application.yml).

```mermaid
flowchart TD
    UI["Vue + Nginx · 5175"] --> GW["Gateway · 8080"]
    API["API client"] --> GW
    GW -->|Login and sessions| Auth["auth-service"]
    GW -->|Orders and notifications| Logistics["logistics-service"]
    Auth -->|Verification SMS| Msg["msg-service"]
    Logistics -->|Request draft| Agent["agent-service"]
    Logistics -->|Submit SMS| Msg
    Msg -->|Publish task| Kafka[("Kafka")]
    Kafka -->|Consume task| Handler["SMS handler in msg-service"]
    Handler -->|Send| Stub["SMS stub"]
    Handler -. Report channel result .-> Logistics
```

[**Nacos**](infra/nacos/README.md) resolves service names and supplies optional configuration overrides. The gateway uses Spring Cloud LoadBalancer and route-level circuit breakers. Services call each other over HTTP with OpenFeign. Kafka separates message submission from channel processing inside `msg-service`.

| Component | Port | MySQL database | Responsibility |
|---|---:|---|---|
| [gateway](gateway/) | 8080 | — | Check bearer tokens against Redis, sign user identity headers and route requests |
| [auth-service](services/auth-service/) | 8081 | `sentinel_auth` | Manage users, roles, Redis sessions and verification codes |
| [msg-service](services/msg-service/) | 8082 | `sentinel_msg` | Render SMS templates, deduplicate messages in Redis, dispatch and report results |
| [logistics-service](services/logistics-service/) | 8083 | `sentinel_logistics` | Scope order queries, coordinate notifications and retry failed submissions |
| [agent-service](services/agent-service/) | 8084 | `sentinel_agent` | Prepare notification drafts and record how each draft was produced |

Each business service has its own MySQL 8 instance and Flyway migrations under `src/main/resources/db/migration`. For example, the [order query](services/logistics-service/src/main/java/com/aroura/logistics/service/OrderQueryService.java) filters merchant orders using a local `merchant.owner_username` column, avoiding a join against the auth database.

### What happens to one notification?

An operator triggers the demo with `POST /api/logistics/notify/send`. The [business overview](docs/BUSINESS.md) also describes automatic detection and work orders. The [logistics application](services/logistics-service/src/main/java/com/aroura/logistics/LogisticsApplication.java) excludes the domain library's [scheduled anomaly scan](sentinel-logistics/src/main/java/com/aroura/sentinel/logistics/task/AnomalyScanTask.java), so a stalled parcel alone will not trigger this flow.

1. **Check for a duplicate.** [Logistics](services/logistics-service/src/main/java/com/aroura/logistics/service/LogisticsNotifyService.java) checks the order number, shipment node and recipient role. By default, a matching `PENDING`, `SENT` or `DISPATCHED` record in the past 24 hours suppresses a new request.
2. **Prepare the draft.** [ContentGenAgent](sentinel-agent/src/main/java/com/aroura/sentinel/agent/agent/ContentGenAgent.java) looks for a template by node and language, then tries Qwen via LangChain4j. A model error produces fallback text and a `degraded` log entry. If the agent service itself is unreachable, logistics supplies its own text.
3. **Submit the SMS.** Logistics saves the draft and a unique dispatch ID in `notification_record` as `PENDING`. The [messaging adapter](services/logistics-service/src/main/java/com/aroura/logistics/client/MsgNotificationSender.java) calls `POST /send` with template **3**, the `orderNo` variable and the dispatch ID. Submission acceptance moves a pending record to `SENT`.
4. **Process the receipt.** A Kafka consumer runs the SMS handler against the local stub. The [receipt listener](services/msg-service/src/main/java/com/aroura/msg/receipt/ReceiptEventListener.java) calls `POST /internal/notify/receipt` asynchronously. A matching positive receipt moves `PENDING` or `SENT` to `DISPATCHED`. This confirms channel acceptance only. A failed callback can leave the record at `SENT`.

The [retry task](services/logistics-service/src/main/java/com/aroura/logistics/task/NotificationRetryTask.java) recovers initial submissions after 10 minutes and claimed retries after their 60-second lease expires. Each retry gets a fresh dispatch ID. Eligible failures use exponential backoff with a default limit of five counted failures. Missing recipients and disabled dispatch produce a terminal `SKIPPED` record.

## Quick start

Use **JDK 21** (the [CI](.github/workflows/ci.yml) build JDK), Maven, Docker with Compose v2, Bash and curl. The application images run on Java 17. Docker builds the Vue app as part of the stack.

From the repository root, create the local Compose environment if it does not already exist, then start the stack. The [sample credentials](infra/docker/.env.example) are for local use only.

```bash
test -f infra/docker/.env || cp infra/docker/.env.example infra/docker/.env
bash infra/tools/up.sh
```

[up.sh](infra/tools/up.sh) packages the services, builds the images, starts Compose and waits for a successful gateway login. The [smoke test](infra/tools/smoke_closed_loop.sh) then prints the following line on success.

```text
✅ SMOKE PASS：登录+通知闭环三库落行
```

The test picks a seeded order, requests a buyer SMS and checks three databases. It allows time for Kafka processing and accepts either logistics status below because the receipt arrives asynchronously.

| Record | Passing result |
|---|---|
| `sentinel_logistics.notification_record` | `SENT` or `DISPATCHED` for the order, node and buyer |
| `sentinel_agent.agent_call_log` | `success` or `degraded` for the order and node |
| `sentinel_msg.sms_record` | Status `10` for the buyer's phone number |

Open the [Vue console](http://localhost:5175) or call the gateway at `http://localhost:8080`. These are the only ports published by default. If 5175 is unavailable, set `FRONTEND_PORT` in `infra/docker/.env`. If you change `MYSQL_ROOT_PASSWORD`, export the same value in the shell running the smoke test.

## Try the API

Run these commands in the same Bash session against the local demo. The login uses the URL-encoded username `张伟`. The example sends a notification for [seed order](services/logistics-service/src/main/resources/db/migration/V1__baseline.sql) `OMT-SEED-0008` at its `IN_TRANSIT` node.

```bash
GW=http://localhost:8080
TOKEN=$(curl -fsS "$GW/api/auth/login" \
  --data 'username=%E5%BC%A0%E4%BC%9F&password=Admin@123' \
  | grep -oE '"token":"[a-f0-9]+"' | head -1 | cut -d'"' -f4)

curl -fsS "$GW/api/logistics/orders?page=1&size=5" \
  -H "Authorization: Bearer $TOKEN"

curl -fsS -X POST "$GW/api/logistics/notify/send" \
  -H "Authorization: Bearer $TOKEN" \
  --data 'orderNo=OMT-SEED-0008&node=IN_TRANSIT&role=buyer&channel=sms'
```

The order response includes `viewer`, `role`, `scoped` and `rows`. The notification response includes the saved record under `notification`. A suppressed duplicate returns `"notification": null`. Only `ADMIN` and `OPERATOR` can trigger a notification.

### Local demo accounts

| Username | Password | Role |
|---|---|---|
| `张伟` | `Admin@123` | ADMIN |
| `刘洋` | `Operator@123` | OPERATOR |
| `王芳` | `Cs@123` | CUSTOMER_SERVICE |
| `陈浩` | `Merchant@123` | MERCHANT — sees only their own orders |
| `赵敏` | `Finance@123` | FINANCE |

## Tests and local development

Run the backend tests with the same Maven steps as CI.

```bash
mvn -B -ntp -N install
mvn -B -ntp test
```

With the stack running, inspect the services or repeat the smoke test. Docker mode runs the database checks inside the containers, so the host needs no MySQL client.

```bash
docker compose -f infra/docker/compose.infra.yml ps
SMOKE_DOCKER=1 bash infra/tools/smoke_closed_loop.sh
```

- **Debug ports.** Start with `DEV_PORTS=1 bash infra/tools/up.sh` to add the [loopback-only mappings](infra/docker/compose.dev.yml) for services, databases, Nacos, Redis, Kafka and ZooKeeper.
- **Observability.** The [Compose file](infra/docker/compose.infra.yml) provides Prometheus and Zipkin under the optional `observability` profile. Trace export is disabled by default. Starting Zipkin alone leaves export disabled.
- **Shutdown.** Run `bash infra/tools/down.sh` to stop the default stack and retain its data volumes.

## Further reading

| Guide | What to look for |
|---|---|
| [Business overview](docs/BUSINESS.md) | Shipment lifecycle, exception types, roles and the broader product workflow |
| [Architecture](docs/ARCHITECTURE.md) and [design notes](DESIGN.md) | Domain boundaries and design rationale. For current routing, retries and observability, use the implementation links above. |
| [Nacos guide](infra/nacos/README.md) | Service discovery, configuration overrides and refresh behavior |
| [Benchmarks](docs/BENCHMARKS.md) | Historical Docker measurements on MySQL 5.7, including concurrency and agent outages |

## Credits and license

The message delivery engine and several domain libraries derive from [austin](https://github.com/ZhongFuCheng3y/austin). See the repository's [Apache License 2.0](LICENSE).
