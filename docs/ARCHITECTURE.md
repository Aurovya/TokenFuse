# Sentinel architecture

Sentinel runs a Vue application, a Spring Cloud gateway and four Spring Boot services. The default deployment supports authentication, order queries and operator-triggered notifications. A buyer SMS is a useful way to follow the system because it crosses the gateway, three service databases and a Kafka queue.

**The key distinction is who accepted the message.** The notification API reports submission to the message service. The SMS channel answers later. In the local stack, a simulator supplies that answer.

[System map](#1-system-map) · [Notification flow](#2-follow-one-notification) · [Retries](#3-status-and-recovery) · [Service calls](#4-service-discovery-and-http-contracts) · [Data](#5-data-ownership) · [Access](#6-request-routing-and-access-control) · [Operations](#7-deployment-and-observability) · [Verification](#8-verification)

## 1. System map

The [Compose stack](../infra/docker/compose.infra.yml) publishes two entry points. A browser loads Vue from Nginx on port 5175. A client can also call port 8080 directly. Both paths reach the same [gateway routes](../gateway/src/main/resources/application.yml).

```mermaid
flowchart TD
    UI["Vue + Nginx · 5175"] -->|/api/| GW["Gateway · 8080"]
    Client["API client"] --> GW
    GW -->|Session lookup| Redis[("Redis")]
    GW -->|Authentication| Auth["auth-service"]
    GW -->|Orders and notifications| L["logistics-service"]
    Auth -->|Sessions and codes| Redis
    Auth -->|Verification SMS| M["msg-service"]
    L -->|Request draft| A["agent-service"]
    L -->|Submit notification| M
    M -->|Publish| K[("Kafka")]
    K -->|Consume| H["SMS handler in msg-service"]
    H -->|Deduplication| Redis
    H -->|Submit SMS| S["SMS simulator"]
    H -. Channel result via msg-service .-> L
```

The diagram follows business requests. All five Java applications register with **Nacos**. Each business service owns a separate MySQL instance. The gateway has no database.

| Process | Container port | Responsibility | Source |
|---|---:|---|---|
| `sentinel-gateway` | 8080 | Resolve routes, validate sessions, sign user identity and handle route failures | [Gateway](../gateway/) |
| `auth-service` | 8081 | Check credentials, issue and revoke sessions, manage verification codes | [AuthService](../services/auth-service/src/main/java/com/aroura/sentinel/web/service/AuthService.java) |
| `msg-service` | 8082 | Render templates, publish and consume delivery tasks, record SMS results and report receipts | [MsgApplication](../services/msg-service/src/main/java/com/aroura/msg/MsgApplication.java) |
| `logistics-service` | 8083 | Filter order queries, coordinate notifications, apply receipts and retry failures | [LogisticsApplication](../services/logistics-service/src/main/java/com/aroura/logistics/LogisticsApplication.java) |
| `agent-service` | 8084 | Generate a notification draft and log the invocation | [AgentApplication](../services/agent-service/src/main/java/com/aroura/agent/AgentApplication.java) |

### What runs in this deployment

The [Maven reactor](../pom.xml) builds shared libraries alongside the five applications. Each application's component scan determines which library features run.

- **Logistics** loads the order and notification data access code from [sentinel-logistics](../sentinel-logistics/). It excludes that library's scheduled tasks, including [AnomalyScanTask](../sentinel-logistics/src/main/java/com/aroura/sentinel/logistics/task/AnomalyScanTask.java). The service schedules notification recovery itself. A parcel lingering at a hub does not automatically start the flow below.
- **Agent** loads the content generator from [sentinel-agent](../sentinel-agent/). Its application excludes diagnosis, work-order triage, support routing, ETA prediction and route advice. The only business controller in this process exposes internal draft generation.
- **Messaging** uses [sentinel-service-api](../sentinel-service-api/) for request and response types, [sentinel-service-api-impl](../sentinel-service-api-impl/) for submission, [sentinel-support](../sentinel-support/) for storage and messaging adapters, and [sentinel-handler](../sentinel-handler/) for consumption. Its own pipeline excludes the library's agent actions.
- **Frontend** includes screens for the broader [business workflow](BUSINESS.md). The [API client](../frontend-vue/src/api/index.js) references more operations than the gateway routes. For example, the current gateway has no billing, work-order or direct agent route.

## 2. Follow one notification

An administrator or operator calls `POST /api/logistics/notify/send`. The [README example](../README.md#try-the-api) uses order `OMT-SEED-0008`, node `IN_TRANSIT`, role `buyer` and channel `sms`. The sequence shows a successful submission with the receipt arriving after the HTTP response. The consumer runs independently and can finish earlier.

```mermaid
sequenceDiagram
    participant C as Client
    participant G as Gateway
    participant L as Logistics
    participant A as Agent
    participant M as Messaging
    participant K as Kafka
    participant S as SMS stub

    C->>G: POST /api/logistics/notify/send
    G->>L: Forward signed user identity
    L->>L: Check role, recent notifications and order
    L->>A: POST /internal/agent/generate
    A->>A: Prepare draft and log invocation
    A-->>L: Draft text
    L->>L: Insert PENDING with draft and dispatch ID
    L->>M: POST /send with template ID, receiver, orderNo and bizId
    M->>K: Submit task to sentinelBusiness
    M-->>L: SendResponse with code 0
    L->>L: Mark SENT
    L-->>G: Return notification record
    G-->>C: Return current status
    K-->>M: Consume task
    M->>S: Submit rendered SMS
    S-->>M: Report channel acceptance
    M->>M: Save sms_record and publish local event
    M->>L: POST /internal/notify/receipt
    L->>L: Change SENT to DISPATCHED
```

### 2.1 Select the recipient and prepare the draft

[NotifyController](../services/logistics-service/src/main/java/com/aroura/logistics/web/NotifyController.java) validates the parameters. [LogisticsNotifyService](../services/logistics-service/src/main/java/com/aroura/logistics/service/LogisticsNotifyService.java) checks for a recent notification before calling the agent. A match returns `duplicate: true` and skips the remaining work.

The endpoint supports buyer SMS. Logistics reads the buyer's language from the order and accepts a trimmed `buyer_phone` of 6–15 digits. Missing or invalid phone numbers result in `SKIPPED`.

| Condition | Draft saved by logistics | Agent audit |
|---|---|---|
| Model returns usable text | Generated text | `success` |
| No model key or model call throws | Agent's default text | `degraded` |
| Agent request fails or returns blank text | Logistics' own order-and-node message | An agent log row is not guaranteed |

[ContentGenAgent](../sentinel-agent/src/main/java/com/aroura/sentinel/agent/agent/ContentGenAgent.java) first calls [TemplateTool](../sentinel-agent/src/main/java/com/aroura/sentinel/agent/tool/TemplateTool.java). That adapter currently returns `null` because message templates belong to the message service. [AgentLlmConfig](../services/agent-service/src/main/java/com/aroura/agent/config/AgentLlmConfig.java) selects a LangChain4j DashScope client using `qwen-plus` when a key is present. Without a key, it supplies a local implementation that triggers the fallback.

**The buyer SMS has a separate source of text.** Logistics stores the draft in `notification_record.content`. Its message request supplies template ID `3` by default, with `orderNo` as the only template variable. The message service renders the SMS from its own `message_template` row. Reviewing the saved draft alone cannot establish what the provider received.

### 2.2 Submit, consume and report

Logistics owns the [NotificationSender](../services/logistics-service/src/main/java/com/aroura/logistics/service/NotificationSender.java) interface and all retry decisions. [MsgNotificationSender](../services/logistics-service/src/main/java/com/aroura/logistics/client/MsgNotificationSender.java) maps one attempt to the [austin](https://github.com/ZhongFuCheng3y/austin)-derived engine's `SendRequest` and interprets response code `0` as submission acceptance. The adapter passes the attempt identifier as `bizId`. The public send response retains the original `traceId`.

1. The [submission pipeline](../sentinel-service-api-impl/src/main/java/com/aroura/sentinel/service/api/impl/config/PipelineConfig.java) checks the request, assembles tasks, validates the result and submits to Kafka. [KafkaSendMqServiceImpl](../sentinel-support/src/main/java/com/aroura/sentinel/support/mq/kafka/KafkaSendMqServiceImpl.java) calls `KafkaTemplate.send` without waiting for its future. A successful HTTP submission can precede broker acknowledgement.
2. The same service consumes `sentinelBusiness`. [MsPipelineConfig](../services/msg-service/src/main/java/com/aroura/msg/config/MsPipelineConfig.java) orders the stages as discard, quiet-hours policy, deduplication, sensitive-word processing and dispatch. A task filtered out before dispatch may produce no SMS receipt.
3. [SmsHandler](../sentinel-handler/src/main/java/com/aroura/sentinel/handler/handler/impl/SmsHandler.java) saves nonempty provider results to `sms_record`. For a task with a business ID, it publishes a Spring event indicating whether any result has success status `10`. The [demo channel account](../services/msg-service/src/main/resources/db/migration/V2__sms_stub_account.sql) points to `sms-stub:18999`.
4. [ReceiptEventListener](../services/msg-service/src/main/java/com/aroura/msg/receipt/ReceiptEventListener.java) reports the result asynchronously over HTTP. This is an in-process event followed by a Feign call. A failed callback is logged and has no durable retry queue.

## 3. Status and recovery

The logistics database holds the notification state. Each transition describes evidence from a particular part of the system.

| Status | What happened | What happens next |
|---|---|---|
| `PENDING` | Logistics created a notification or claimed a retry | Submit immediately. Recovery picks up stale rows and expired leases. |
| `SENT` | The message service returned code `0` | A positive receipt can advance the row. Missing receipts can leave it here indefinitely. |
| `DISPATCHED` | The SMS channel accepted the request | The demo stops here. There is no carrier confirmation of handset delivery. |
| `FAILED` | Submission failed, the channel rejected the request, or recovery found stale work | The scheduler retries eligible rows. A null `next_retry_at` excludes the row. |
| `SKIPPED` | Dispatch was disabled, the template ID was invalid, or no recipient was available | Automatic retries stop. |

### 3.1 Retry policy

[NotificationRetryTask](../services/logistics-service/src/main/java/com/aroura/logistics/task/NotificationRetryTask.java) runs after a 30-second initial delay and waits 60 seconds between completed scans by default. The [logistics configuration](../services/logistics-service/src/main/resources/application.yml) and [retry migration](../services/logistics-service/src/main/resources/db/migration/V4__notification_retry.sql) define the policy and its persisted fields.

- The task recovers initial `PENDING` rows after ten minutes. For retries, it checks lease expiry independently of the original creation time. Recovery sets `FAILED` and makes the row immediately eligible without increasing `retry_count`.
- Each pass can reclaim up to 50 stale rows and select up to 50 due failures. One conditional update checks the failure count and due time, sets `PENDING`, replaces `dispatch_id` and records a 60-second lease in `next_retry_at`. Only the worker that changed the row proceeds.
- A retry reuses the record, resolves the current buyer contact and submits again. It skips draft generation. Failures increment `retry_count` and set `last_error`. The default delays are 30, 60, 120 and 240 seconds. These are minimum waits because retries run on the next eligible scan.
- The fifth counted failure clears `next_retry_at`. The row remains `FAILED` for investigation. The scheduler does not revisit `SENT` rows.

### 3.2 Duplicate and ordering limits

[NotificationDao](../sentinel-logistics/src/main/java/com/aroura/sentinel/logistics/dao/NotificationDao.java) checks the order number, node and role over a default 24-hour window. It counts `PENDING`, `SENT` and `DISPATCHED`. Concurrent requests can both pass the check before either inserts a row. Message-side Redis deduplication operates independently.

The [V5 migration](../services/logistics-service/src/main/resources/db/migration/V5__notification_dispatch_id.sql) adds a nullable, unique `dispatch_id`. New attempts append a UUID to the business trace. Legacy callbacks match by `trace_id` only when a single non-deleted row with a null `dispatch_id` matches. Ambiguous and unmatched callbacks leave the data unchanged. During rollout, drain older logistics instances before sending new attempts because older readers only recognize the original trace.

Each write checks the row ID, current dispatch ID and source status in SQL. A receipt can move `PENDING` or `SENT` to `DISPATCHED` or `FAILED`. An HTTP acceptance can only advance `PENDING` to `SENT`. An early receipt therefore survives a later HTTP response. Duplicate rejections cannot increment the same failure twice. Once an attempt has failed, later receipts for it are ignored, even if the provider eventually accepted the SMS.

## 4. Service discovery and HTTP contracts

The gateway resolves `lb://auth-service` and `lb://logistics-service` through Nacos and Spring Cloud LoadBalancer. The Feign clients below use discovery when their URL properties are empty. The [Nacos guide](../infra/nacos/README.md) describes registration and configuration overrides.

| Caller → service | HTTP contract | Connect / read | Failure handling |
|---|---|---|---|
| Auth → messaging | [POST /send](../services/auth-service/src/main/java/com/aroura/sentinel/web/client/AuthMsgClient.java) with verification template `1011` | 3 s / 5 s | Circuit breaker. On submission failure, auth clears the code and throttle keys and reports failure. |
| Logistics → agent | [POST /internal/agent/generate](../services/logistics-service/src/main/java/com/aroura/logistics/client/AgentClient.java) | 3 s / 8 s | Logistics supplies default text. |
| Logistics → messaging | [POST /send](../services/logistics-service/src/main/java/com/aroura/logistics/client/MsgClient.java) with `SendRequest` | 3 s / 8 s | An exception or a response code other than `0` schedules recovery. |
| Messaging → logistics | [POST /internal/notify/receipt](../services/msg-service/src/main/java/com/aroura/msg/receipt/LogisticsReceiptClient.java) with `bizId`, `accepted` and `detail` | 3 s / 5 s | Circuit breaker. The listener logs failures and returns. |

[Gateway circuit breakers](../gateway/src/main/java/com/aroura/gateway/config/GatewayCircuitBreakerConfig.java) protect the two routes separately. The configured time limit is 20 seconds. When a circuit routes to the [fallback controller](../gateway/src/main/java/com/aroura/gateway/web/FallbackController.java), it returns HTTP 200 with business status `B0001`. Check the response body before treating an HTTP 200 as success.

[Auth](../services/auth-service/src/main/resources/application.yml) and [messaging](../services/msg-service/src/main/resources/application.yml) enable Feign circuit breakers. Logistics leaves them off for its two clients. This keeps a fast rejection from an open circuit from consuming a dispatch attempt without contacting messaging.

The four business services import `optional:nacos:<service-name>.yml` and `optional:nacos:sentinel-common.yml`. The gateway uses discovery without those imports. Compose waits for a healthy Nacos instance even when no overrides have been published. Logistics uses `@RefreshScope` for notification and retry settings. The scheduled scan interval and initial delay are registered at startup.

## 5. Data ownership

Compose creates a MySQL 8 instance and a persistent volume for each service. The [MySQL initialization scripts](../infra/mysql/) create application accounts on first initialization. Each service runs Flyway migrations against its own schema on startup. Schema changes belong in that service's migration directory.

| Database and migrations | Main records | How another service uses the data |
|---|---|---|
| [sentinel_auth](../services/auth-service/src/main/resources/db/migration/) | `sentinel_user`, `role`, `role_menu` | The gateway reads a Redis session containing the username and role. |
| [sentinel_logistics](../services/logistics-service/src/main/resources/db/migration/) | `logistics_order`, `merchant`, `notification_record`, tracking and fulfillment tables | Messaging reports the channel outcome to logistics by HTTP. |
| [sentinel_agent](../services/agent-service/src/main/resources/db/migration/) | `agent_call_log`, `anomaly_knowledge` | Logistics receives the draft in the agent response. |
| [sentinel_msg](../services/msg-service/src/main/resources/db/migration/) | `message_template`, `channel_account`, `sms_record`, `unsubscribe` | Callers submit template IDs and variables through the send API. |

The notification path has no transaction spanning MySQL, Kafka and HTTP. Each service writes its own records. The [merchant migration](../services/logistics-service/src/main/resources/db/migration/V2__owner_username.sql) backfills `merchant.owner_username` locally, so order reads need no join to `sentinel_auth`. That migration is a snapshot and supplies no ongoing synchronization of username changes.

## 6. Request routing and access control

### 6.1 Gateway routes

[Nginx](../frontend-vue/nginx.conf) serves the Vue build and proxies `/api/` over pooled HTTP/1.1 connections. Gateway path predicates select the service. The controllers below determine which operations exist under those paths.

| Method and path | Access through the gateway | Controller |
|---|---|---|
| `POST /api/auth/login` | Public | [AuthController](../services/auth-service/src/main/java/com/aroura/sentinel/web/controller/auth/AuthController.java) |
| `POST /api/auth/sms/send`, `POST /api/auth/sms/login`, `POST /api/auth/sms/register`, `POST /api/auth/sms/reset` | Public verification workflows | AuthController |
| `GET /api/auth/me`, `POST /api/auth/logout` | Bearer session | AuthController |
| `GET /api/logistics/orders` | `ADMIN`, `OPERATOR`, `CUSTOMER_SERVICE`, `MERCHANT`, `FINANCE` | [OrderController](../services/logistics-service/src/main/java/com/aroura/logistics/web/OrderController.java) |
| `POST /api/logistics/notify/send` | `ADMIN`, `OPERATOR` | [NotifyController](../services/logistics-service/src/main/java/com/aroura/logistics/web/NotifyController.java) |

### 6.2 Sessions

Auth stores an opaque token in Redis under `sentinel:token:<token>` with a `username:role` value. The default lifetime is two hours, or seven days with “remember me”. Logout deletes the session. [AuthGlobalFilter](../gateway/src/main/java/com/aroura/gateway/filter/AuthGlobalFilter.java) looks up the bearer token for protected routes. Missing or expired sessions produce HTTP 401.

### 6.3 User identity

The gateway strips identity headers on public requests. On authenticated requests it writes the URL-encoded username and role to `X-User-Name` and `X-User-Role` and attaches `X-Auth-Timestamp` and `X-Auth-Signature`. The gateway implements signing in its reactive stack. The servlet services use the matching [InternalAuth](../sentinel-ms-web/src/main/java/com/aroura/sentinel/ms/web/InternalAuth.java) implementation.

[CurrentUserFilter](../sentinel-ms-web/src/main/java/com/aroura/sentinel/ms/web/CurrentUserFilter.java) checks the signature before decoding the username and setting `currentUser`. An invalid signature yields 401. [RoleCheckInterceptor](../sentinel-ms-web/src/main/java/com/aroura/sentinel/ms/web/RoleCheckInterceptor.java) enforces `@RequireRole` on annotated endpoints and returns 403 for missing or disallowed roles. Unannotated handlers have no role requirement from this interceptor.

### 6.4 Merchant scope

[OrderQueryService](../services/logistics-service/src/main/java/com/aroura/logistics/service/OrderQueryService.java) uses the authenticated merchant's username to restrict both the count and the page query to matching merchants. The other allowed roles see orders across merchants. The response exposes `viewer`, `role`, `scoped` and `scope_user` for inspecting the applied scope.

### 6.5 Internal calls and network boundaries

Compose requires `SENTINEL_INTERNAL_SECRET`. For `/internal/**`, the filter expects a signed service identity in `X-Service-Name`. The [Feign interceptor](../sentinel-ms-web/src/main/java/com/aroura/sentinel/ms/web/feign/FeignInternalInterceptor.java) signs the logistics-to-agent request and the messaging-to-logistics receipt. The shared filter permits a default clock skew of 300 seconds. Running a service without the secret skips signature checking.

The [message controller](../services/msg-service/src/main/java/com/aroura/sentinel/web/controller/SendController.java) exposes `/send`, `/batchSend` and `/recall` outside both `/api/**` and `/internal/**`. The two callers of `/send` forward the request ID without a service signature. The gateway has no route to these endpoints. Their reachability depends on network isolation. The stack uses plain HTTP between containers.

## 7. Deployment and observability

The [parent POM](../pom.xml) pins Spring Boot 2.7.18, Spring Cloud 2021.0.8 and Spring Cloud Alibaba 2021.0.6.2. CI builds with JDK 21. The Java images use Temurin 17 JRE. See [Quick start](../README.md#quick-start) for the environment file and startup command.

### 7.1 Host access

| Compose mode | Host ports | Scope |
|---|---|---|
| [Default](../infra/docker/compose.infra.yml) | `8080` gateway, `5175` frontend | The frontend maps `FRONTEND_PORT` to container port `5173`. These two mappings do not specify a loopback address. |
| [Development override](../infra/docker/compose.dev.yml) | `8081–8084` services, `33061–33064` MySQL, `6381` Redis, `29092` Kafka, `2181` ZooKeeper, `8848/9848/9849` Nacos | `DEV_PORTS=1` adds these mappings on `127.0.0.1` only. |
| `observability` profile | `9090` Prometheus, `9411` Zipkin | Both interfaces bind to `127.0.0.1`. |

The SMS simulator remains internal. Kafka uses a single broker with ZooKeeper. Nacos runs standalone with embedded storage. [up.sh](../infra/tools/up.sh) packages the JARs, stages them under `dist/` and builds the containers. The gateway waits for Redis, Nacos, auth and logistics. It does not wait for agent or messaging. A successful login establishes gateway readiness but leaves notification processing unverified.

### 7.2 Metrics and traces

All five Java applications expose Actuator `health`, `info` and `prometheus` endpoints. The [Prometheus configuration](../infra/docker/prometheus/prometheus.yml) scrapes `/actuator/prometheus` on each container every 15 seconds. The gateway's own Actuator endpoints share its published port. The business services' endpoints stay on their individual service ports.

Spring Cloud Sleuth supplies tracing context. Zipkin export defaults to disabled. Starting the `observability` profile provides a collector, but exporting spans also requires `ZIPKIN_ENABLED=true` in each participating application process.

Compose reads `infra/docker/.env` for variable substitution. The [environment template](../infra/docker/.env.example) lists the demo settings. The current service `environment` blocks do not forward `ZIPKIN_ENABLED` or `DASHSCOPE_API_KEY`. Adding either value to that file alone does not set it inside the Java containers.

### 7.3 Investigating one notification

| Identifier | Where to find it | What it connects |
|---|---|---|
| `X-Request-Id` | [Gateway filter](../gateway/src/main/java/com/aroura/gateway/filter/RequestIdGlobalFilter.java), response header and service logs | A caller-provided or generated HTTP request ID, forwarded by Feign when available |
| Sleuth `traceId` and `spanId` | Application logs and optionally Zipkin | Instrumented operations and their timing |
| Business trace | [SentinelContext](../sentinel-logistics/src/main/java/com/aroura/sentinel/logistics/context/SentinelContext.java), `notification_record.trace_id`, `agent_call_log.trace_id` | The order, node, language and role for a logical notification |
| Dispatch ID | `notification_record.dispatch_id`, task and receipt `bizId` | The current attempt. Each retry replaces this value. |

For example, `OMT-SEED-0008|IN_TRANSIT|zh|buyer` is a business ID. Multiple attempts can share it. The [SMS schema](../services/msg-service/src/main/resources/db/migration/V1__baseline.sql) has no `bizId` column. When a row remains `SENT`, inspect the SMS results by recipient, template and time, then check the receipt listener logs. A phone-number match alone cannot identify a unique attempt.

## 8. Verification

[CI](../.github/workflows/ci.yml) runs Maven tests and a separate Compose deployment job on pull requests and pushes to `main`. The [notification tests](../services/logistics-service/src/test/java/com/aroura/logistics/service/LogisticsNotifyServiceTest.java) cover dispatch outcomes and recovery decisions. The [shared web tests](../sentinel-ms-web/src/test/java/com/aroura/sentinel/ms/web/) exercise identity verification.

The [smoke script](../infra/tools/smoke_closed_loop.sh) logs in through the gateway, selects an order with a suitable phone number and no previous buyer notification, and submits an SMS with a fresh node value. It checks three results.

| Database | Passing evidence |
|---|---|
| Logistics | Latest matching notification for that order, node and buyer is `SENT` or `DISPATCHED`. |
| Agent | The matching order and node have a `success` or `degraded` call log. |
| Messaging | The latest SMS record for the phone has status `10`. |

A passing run can use fallback text and finish before the callback arrives. It does not establish that a live model ran, a handset received an SMS or every receipt reached logistics. Conversely, logistics can continue during an agent outage while this test fails because it requires an agent audit row.

For workload measurements, [BENCHMARKS.md](BENCHMARKS.md) records an earlier MySQL 5.7 run. [DESIGN.md](../DESIGN.md) explains the original service boundaries and extension conventions.
