# So-T-Res

ISO 8583 to REST Api

![](.diagram/img.png)

---

## Table of Contents

- [Overview](#overview)
- [Architecture](#architecture)
- [Project Structure](#project-structure)
- [Features](#features)
- [API Reference](#api-reference)
- [Configuration](#configuration)
- [Local Development](#local-development)
- [Database](#database)
- [License](#license)

---

## Overview

sotres is a gateway that translates inbound ISO 8583 card-transaction messages from an upstream switch/acquirer into REST calls against a downstream payment API, then maps the REST response back into an ISO 8583 reply. 
It owns the wire protocol, the request/response field mapping (via configurable JSLT templates), correlation of async replies, and failure recovery (retry + dead-letter) for the downstream leg.

Secondary responsibilities:
- Operational endpoints to drive the ISO 8583 connection (sign-on/sign-off/echo) and to inspect/repair failed transactions
- DB-backed configuration (routing tables, currency fractions, response-code mappings) that can be hot-reloaded without a restart
- Per-request audit logging with PAN/PCI-sensitive field masking in logs

**Runtime**: `Spring Boot 3.5.16` · `Java 25` · `Servlet (Tomcat)` + `virtual threads` · `PostgreSQL`

---

## Architecture

```
                 Upstream ISO 8583 switch/acquirer
                            │
                            ▼
              ┌───────────────────────────┐
              │  Netty (jReactive-8583)   │
              │  InboundDispatcher        │
              │  + InboundClassifier      │
              └─────────────┬─────────────┘
                            │ classified once (never block here)
                            ▼
              ┌───────────────────────────┐
              │  Participants             │
              │  TransactionProcessor-    │
              │  Participant,             │
              │  TransactionResponse-     │
              │  Participant              │
              │  TransactionLifecycle,    │
              │  TransactionReplyPolicy   │
              │  (virtual-thread          │
              │  executors)               │
              └─────────────┬─────────────┘
                            ▼
              ┌───────────────────────────┐
              │  Strategy + JSLT          │
              │  transform (request/      │
              │  response field mapping)  │
              └─────────────┬─────────────┘
                            ▼
              ┌───────────────────────────┐
              │  RestSender (Apache       │
              │  HttpClient 5, Spring     │
              │  Retry + dead-letter)     │
              └─────────────┬─────────────┘
                            ▼
                 Downstream REST payment API


        Operators / internal tooling
                            │
                            ▼
              ┌───────────────────────────┐
              │  REST Layer               │
              │  (api/internal/*          │
              │  Controllers)             │
              └─────────────┬─────────────┘
                            ▼
              ┌───────────────────────────┐
              │  Service Layer            │
              └─────────────┬─────────────┘
                            ▼
              ┌───────────────────────────┐
              │  Repository Layer         │
              │  (Spring Data JPA)        │
              └─────────────┬─────────────┘
                            ▼
                       PostgreSQL
```
![](.diagram/sotres_architecture.png)

### Key design decisions

**Never block the Netty event loop**
A transaction that goes to a handler is handed off from the ISO client's message thread onto a dedicated virtual-thread executor (`isoTransactionAsyncTaskExecutor`) before any blocking work — JSLT transform, JDBC, the outbound REST call — runs. That executor's rejection policy is deliberately `ABORT`, never `CALLER_RUNS`: under saturation, `CALLER_RUNS` would execute a full transaction on the event loop thread, stalling every ISO 8583 connection sharing it. A second, separate executor (`isoTransactionResponseAsyncTaskExecutor`) completes correlated responses so a fast completion never queues behind a slow in-flight transaction.

**One reply decision per message**
`TransactionReplyPolicy` decides what the acquirer is told, from an intake refusal to the host's answer, for any outbound protocol: a `SenderProtocolStrategy` only carries the transaction to the host. `IsoResponseSender` writes at most one reply per message. `TransactionLifecycle` owns tracing, the hand-off, the in-flight bulkhead and the cleanup. See [ADR-0005](docs/adr/0005-one-reply-decision-per-transaction-message.md).

**Two correlation modes for outbound calls**
`CorrelationRegistry` backs both `CALLBACK` (fire-and-forget; the reply is matched and delivered asynchronously) and `RESPONSE` (`EnhancedIsoClient.send()` blocks the calling virtual thread on a `CompletableFuture` until the matching reply arrives or times out) modes behind one Caffeine-backed primitive, so a late or duplicate reply is classified (`SUCCESS` / `LATE_RESPONSE` / `ORPHAN`) rather than silently dropped or double-processed.

**Bulkhead sized from the executor, not independently**
`BulkheadConfiguration` derives its `Semaphore` permit count from the same executor's `maxPoolSize + queueCapacity + headroom` rather than a standalone number, so admission control can never drift out of sync with the pool it's protecting. Both the derived and the explicit path fail fast at startup on a non-positive or misconfigured value — a silently-zero bulkhead would shed 100% of transactions with no signal that anything was wrong.

**JSLT as the mapping layer**
Request/response field mapping between ISO 8583 and the downstream REST contract is expressed as JSLT templates stored in `system_properties` and compiled once into a Caffeine cache (`JsltTransformationHelper`), keyed by group + selector. A missing template is a deliberate pass-through, not an error; a broken template is cached as pass-through too, so a bad template degrades one selector's mapping rather than failing the connection — while `POST /internal-api/jslt/_reload*` still reports the compile failure loudly to the operator.

**Dead-letter keeps the original, unmasked payload**
When `RestSenderRetryListener` exhausts the retry budget for an outbound call, it persists the exact original request/response/headers to `dead_letter_process` — deliberately not routed through the PAN-masking helper used for log lines, because dead-letter reprocessing needs the untouched payload to replay it faithfully.

### Sequence Diagrams

#### 1. Inbound transaction (switch-initiated)

![](.diagram/sotres_inbound.png)

#### 2. Outbound CALLBACK mode — no reply-to-a-reply

![](.diagram/sotres_outbound_callback.png)

Covered end-to-end by `CallbackModeE2eTest` (asserts no second ISO message is written back to the switch for the correlated reply) and at the unit level by `IsoResponseSenderTest.SendResponseWithObservation`, `RequestContextHelperTest` and `InboundClassifierTest`. `InboundClassificationE2eTest` covers late, orphan and back-to-back replies.

#### 3. Outbound RESPONSE mode

![](.diagram/sotres_outbound_response.png)

#### 4. Network management (connect, sign on, echo, sign off)

![](.diagram/sotres_network.png)

---

## Project Structure

```
src/main/java/com/nantaaditya/sotres/
├── api/                            # REST controllers
│   ├── ExampleController           # Health-check-style demo endpoints
│   └── internal/                   # Operational/admin endpoints
│       ├── DeadLetterProcessController   # Purge/retry failed downstream calls
│       ├── EventLogController            # Purge old audit-log rows
│       ├── JsltAdminController           # Manage JSLT request/response templates
│       ├── NetworkController             # ISO 8583 sign-on/sign-off/echo control
│       └── SystemPropertiesController    # View/reload DB-backed config groups
├── client/                         # Outbound REST client to the downstream payment API
├── configuration/                  # Bean wiring: executors, bulkhead, retry, tracing, JPA auditing
├── entity/                         # JPA entities
│   ├── DeadLetterProcess           # Failed outbound calls pending retry
│   ├── EventLog                    # Per-request audit trail
│   └── SystemProperties            # DB-backed config values + JSLT templates
├── factory/                        # Retry-template construction per named client config
├── helper/                         # Cross-cutting helpers — masking, caching, ISO field parsing, correlation
├── interceptor/                    # Servlet filter/interceptor pipeline (context capture, audit logging)
├── listener/                       # Spring Retry listener → dead-letter persistence on exhaustion
├── model/
│   ├── constant/                   # Response codes, header/config-group constants
│   ├── dto/                        # Internal data transfer objects
│   ├── error/                      # Domain exceptions
│   ├── logger/                     # Structured log message builders
│   ├── request/                    # API request types
│   └── response/                   # API response types
├── participant/                    # ISO 8583 message listeners, transaction lifecycle and reply policy
├── properties/                     # @ConfigurationProperties bindings
│   └── embedded/                   # Nested config records (per-key pools, retry, cache, bulkhead)
├── repository/                     # Spring Data JPA repositories
├── service/
│   ├── impl/                       # Service implementations
│   └── internal/                   # Service interfaces for internal/admin operations
└── strategy/
    ├── outgoing/                   # Outbound protocol strategy (REST)
    └── transaction/                # Per-selector transaction handler contract
```

---

## Features

### ISO 8583 transaction processing

Receives inbound ISO 8583 messages (e.g. `0200` authorization) from the upstream switch, maps request/response fields via JSLT, calls the downstream REST payment API, and replies with the corresponding ISO 8583 response (`0210`). No HTTP endpoint — driven entirely by the Netty ISO 8583 listener.

### Network control

Sign-on is sent after every (re)connect and repeated until the host approves it. While not signed on,
inbound transaction requests are answered with DE39 `91` and outbound requests are rejected. After a
sign-off (from this API or the host) the TCP connection stays open, and only a manual sign-on or a
sign-on request from the host lifts it. A restart does not remember it. A sign-on requested while
already signed on is sent once, and a decline leaves the approved session in place. The gateway
supports one instance per ISO server.

### Transaction rules

An inbound transaction request without a numeric DE4, without a product indicator (`PI`) in DE48, or
with a DE28 that is not `C` or `D` followed by eight digits, is answered with DE39 `30`. No ISO reply is sent when the downstream call times out, or when it
returns a response code listed in `system_properties` (`response` / `silent_codes`). A reply from the
host whose selector is not in the list of the active registry type is logged and dropped: nothing is
forwarded and nothing is written back.

**`GET /internal-api/network/sign-on`**
Initiates the ISO 8583 sign-on handshake with the upstream host.

**`GET /internal-api/network/sign-off`**
Initiates the ISO 8583 sign-off handshake.

**`GET /internal-api/network/echo`**
Sends an ISO 8583 echo to verify upstream connectivity.

### JSLT template administration

**`GET /internal-api/jslt/templates`**
Returns the current request/response JSLT templates configured for a selector.

**`PUT /internal-api/jslt/template`**
Creates or updates the JSLT template for a selector and direction, then evicts that entry from the compiled-expression cache.

**`POST /internal-api/jslt/_reload`**
Evicts and re-fetches both directions of a selector's templates, reporting a compile failure as a `400` rather than silently caching it.

**`POST /internal-api/jslt/_reload-all`**
Clears the entire template cache and re-warms every configured selector, reporting per-selector compile status.

### Dead-letter retry and recovery

**`POST /internal-api/dead_letter_process/_retry`**
Replays failed downstream calls matching a process type/name, up to a batch size, asynchronously.

**`DELETE /internal-api/dead_letter_process`**
Purges dead-letter records older than a given age, asynchronously.

### Configuration management

**`GET /internal-api/configurations`**
Returns the in-memory values for a DB-backed configuration group (currency fractions, routing tables, response-code mappings, etc.).

**`PUT /internal-api/configurations/_reload`**
Reloads a configuration group from the database into the in-memory cache without a restart.

### Operational utilities

| Feature | Description |
|---|---|
| `DELETE /internal-api/event_log` | Purge audit-log rows older than a given age, asynchronously |
| `GET /api/example`, `GET /api/example/error` | Health-check-style demo endpoints showing the success/error response envelope |

---

## API Reference

All responses share a common envelope:

```json
{
  "response": {
    "code": "000",
    "description": "success",
    "time": "2026-09-03T10:30:45.123+07:00"
  },
  "data": {},
  "error": null
}
```

Optional request headers `x-client-id`, `x-request-id`, `x-request-time` are echoed on the response, along with `x-received-time` and `x-response-time`.

**Response codes**

| Code | Constant | HTTP Status | Meaning |
|------|----------|-------------|---------|
| `000` | `SUCCESS` | 200 | Request processed successfully |
| `900` | `INVALID_PARAMS` | 400 | Validation failure |
| `998` | `BAD_REQUEST` | 400 | Business rule rejection |
| `999` | `INTERNAL_ERROR` | 500 (via exception handler) / 400 (direct controller build) | Unexpected server error — the message itself is never included in the response body |

---

### Network

#### `GET /internal-api/network/sign-on`

Initiates the ISO 8583 sign-on handshake with the upstream host.

**Response `200`**
```json
{
  "response": { "code": "000", "description": "success", "time": "..." },
  "data": true
}
```

#### `GET /internal-api/network/echo`

Sends an ISO 8583 echo to verify upstream connectivity.

**Response `200`**
```json
{
  "response": { "code": "000", "description": "success", "time": "..." },
  "data": true
}
```

---

### Dead Letter Process

#### `POST /internal-api/dead_letter_process/_retry`

**Request**
```json
{
  "processType": "client",
  "processName": "transaction",
  "size": 10
}
```

**Response `200`**
```json
{
  "response": { "code": "000", "description": "success", "time": "..." },
  "data": true
}
```

**Response `400` (validation failure)**
```json
{
  "response": { "code": "900", "description": "invalid parameters", "time": "..." },
  "error": { "violations": { "processType": ["NotBlank"], "size": ["MustPositive"] } }
}
```

#### `DELETE /internal-api/dead_letter_process?days=30`

Purges dead-letter rows older than `days` (default `30`), asynchronously.

---

### JSLT Admin

#### `GET /internal-api/jslt/templates?selector=20.97-E001`

**Response `200`**
```json
{
  "response": { "code": "000", "description": "success", "time": "..." },
  "data": {
    "client_spec_request": ".clientId = .merchant.id | .amount = .txn.amount",
    "client_spec_response": ".de39 = .response.responseCode | .amount = .response.amount"
  }
}
```

#### `PUT /internal-api/jslt/template?selector=20.97-E001&group=CLIENT_SPEC_REQUEST`

Request body (`Content-Type: text/plain`, raw JSLT):
```
.clientId = .merchant.id | .amount = .txn.amount | .currency = "IDR"
```

**Response `200`**
```json
{
  "response": { "code": "000", "description": "success", "time": "..." },
  "data": {
    "id": 12345,
    "group": "CLIENT_SPEC_REQUEST",
    "selector": "20.97-E001",
    "template": ".clientId = .merchant.id | .amount = .txn.amount | .currency = \"IDR\""
  }
}
```

#### `POST /internal-api/jslt/_reload?selector=20.97-E001`

**Response `400` (a direction's template failed to compile)**
```json
{
  "response": { "code": "900", "description": "invalid parameters", "time": "..." },
  "error": { "violations": { "template": ["NotValid"] } }
}
```

#### `POST /internal-api/jslt/_reload-all`

**Response `200`**
```json
{
  "response": { "code": "000", "description": "success", "time": "..." },
  "data": {
    "client_spec_request:20.97-E001": true,
    "client_spec_response:20.97-E001": true,
    "client_spec_request:20.98-E002": false
  }
}
```

---

### System Properties

#### `GET /internal-api/configurations?key=CURRENCY_FRACTIONS`

**Response `200`**
```json
{
  "response": { "code": "000", "description": "success", "time": "..." },
  "data": { "360": "2", "840": "2" }
}
```

#### `PUT /internal-api/configurations/_reload?group=CURRENCY_FRACTIONS`

**Response `200`**
```json
{
  "response": { "code": "000", "description": "success", "time": "..." },
  "data": true
}
```

---

### Internal API

These endpoints are intended for platform operations only.

#### `DELETE /internal-api/event_log?days=30`

Purges audit-log rows older than `days` (default `30`), asynchronously.

---

## Configuration

All values are injectable via environment variables. Defaults are shown; the full reference (including sensitivity/prod guidance) lives in `docs/ENVIRONMENT_VARIABLES.md`.

### Server

| Variable | Default | Description |
|---|---|---|
| `SERVER_PORT` | `8080` | HTTP server listen port |
| `CONTEXT_PATH` | `/sotres` | Servlet context path prefix |

### Database

| Variable | Default | Description |
|---|---|---|
| `DB_URL` | `jdbc:postgresql://localhost:5432/boilerplate` | JDBC connection URL |
| `DB_USER` | `postgres` | Database username |
| `DB_PASS` | `changeme` | Database password |
| `DB_POOL_MAX_SIZE` | `10` | HikariCP maximum pool size |
| `DB_POOL_MIN_IDLE` | `10` | HikariCP minimum idle connections |

### ISO 8583

| Variable | Default | Description |
|---|---|---|
| `ISO8583_HOST` | `127.0.0.1` | Upstream acquirer/switch hostname |
| `ISO8583_PORT` | `13001` | Upstream acquirer/switch port |
| `ISO8583_WORKER_THREAD_COUNT` | `100` | jReactive-8583 (Netty) worker thread count |
| `ISO8583_MASKING_ENABLED` | `true` | Mask sensitive ISO fields (e.g. PAN) in logs |
| `FORWARDING_INSTITUTION_ID` | `625` | Acquiring institution ID (DE32) |
| `RECONNECT_INTERVAL` | `60000` | Delay before reconnecting (ms) |
| `NETWORK_TIME_OUT` | `15000` | Wait for a sign-on or echo reply (ms) |
| `NETWORK_IDLE_TIMEOUT` | `60000` | Silence on the connection before an extra echo is sent (ms) |
| `SCHEDULED_ECHO_ENABLED` | `true` | Send periodic echo/heartbeat to upstream |
| `ECHO_INTERVAL` | `30000` | Heartbeat interval (ms) |
| `ECHO_MAX_FAILURE` | `3` | Failed echoes in a row before signing on again |
| `AUTO_SIGN_ON_ENABLED` | `true` | Send sign-on after every (re)connect |
| `SIGN_ON_RETRY_INTERVAL` | `15000` | Resend sign-on until approved (ms) |

All time settings are in milliseconds.

### Downstream REST client

| Variable | Default | Description |
|---|---|---|
| `CLIENT_REGISTRY_TYPE` | `CALLBACK` | Correlation mode: `CALLBACK` (fire-and-forget) or `RESPONSE` (blocking) |
| `TRANSACTION_CLIENT_HOSTNAME` | `http://localhost:8080` | Base URL of the downstream payment API |
| `TRANSACTION_CLIENT_CONNECT_TIMEOUT` | `5000` | TCP connect timeout (ms) |
| `TRANSACTION_CLIENT_READ_TIMEOUT` | `10000` | Response read timeout (ms) |
| `TRANSACTION_MAX_CONNECTION` | `50` | Max concurrent connections to downstream |

### Retry and dead-letter

| Variable | Default | Description |
|---|---|---|
| `TRANSACTION_RETRY_TYPE` | `EXPONENTIAL_RANDOM` | Retry backoff strategy |
| `TRANSACTION_RETRY_MAX_ATTEMPT` | `1` | Maximum retry attempts — raise only if downstream dedupes on `x-request-id` |
| `TRANSACTION_RETRY_DEAD_LETTER` | `true` | Persist exhausted retries to `dead_letter_process` |
| `TRANSACTION_RETRYABLE_EXCEPTIONS` | `org.springframework.web.client.ResourceAccessException:true` | Exceptions that trigger a retry |

### Async, ISO transaction pools, and bulkhead

| Variable | Default | Description |
|---|---|---|
| `TRANSACTION_CORE_POOL_SIZE` / `TRANSACTION_MESSAGE_POOL` | `25` / `90` | ISO transaction virtual-thread executor sizing (fed from the Netty event loop) |
| `ISO_TRANSACTION_REJECTION_POLICY` | `ABORT` | Must stay `ABORT` — never `CALLER_RUNS` (see Architecture) |
| `TRANSACTION_RESPONSE_CORE_POOL_SIZE` / `_MESSAGE_POOL` | `5` / `20` | Response-completion executor sizing — separate pool from the transaction executor |
| `ISO_TRANSACTION_INFLIGHT_HEADROOM` | `10` | Extra bulkhead permits on top of `TRANSACTION_MESSAGE_POOL + TRANSACTION_QUEUE_SIZE` |
| `ASYNC_CORE_POOL_SIZE` / `ASYNC_MAX_POOL_SIZE` | `5` / `25` | Default async executor sizing (audit log / dead-letter cleanup) |

### Logging and masking

| Variable | Default | Description |
|---|---|---|
| `ROOT_LOG_LEVEL` | `INFO` | Root logger level |
| `APPS_LOG_LEVEL` | `json` | Log format: `json` or `text` |
| `SENSITIVE_FIELD` | `cardNo` | CSV list of fields masked in logs |
| `APPS_IGNORED_PATH` | `/actuator/**,/internal-api/**` | Paths excluded from audit event logging |

### Observability

| Variable | Default | Description |
|---|---|---|
| `ACTUATOR_PORT` | `1000` | Actuator endpoints listen port (separate from `SERVER_PORT`) |
| `ACTUATOR_EXPOSED` | `*` | Actuator endpoints to expose — restrict in production |
| `PROMETHEUS_ENABLED` | `true` | Export Prometheus metrics |
| `TRACING_SAMPLING_PROBABILITY` | `1.0` | Trace sampling rate |

---

## Local Development

**Prerequisites**: Java 25, Maven 3.9+, PostgreSQL 16+, Docker (for the Testcontainers-based test suite)

Every configuration value has a working local default, so no environment variables are strictly required to start the app — you only need a reachable PostgreSQL matching the defaults, or overrides pointing at your own instance:

```bash
export DB_URL=jdbc:postgresql://localhost:5432/boilerplate
export DB_USER=postgres
export DB_PASS=changeme
```

Apply the schema once (no Flyway — schema is a static script, `spring.jpa.hibernate.ddl-auto=none`):

```bash
psql "$DB_URL" -f src/main/resources/ddl.sql
```

**Run**
```bash
mvn spring-boot:run
```

**Swagger UI**: `http://localhost:8080/sotres/swagger-ui.html`

**Actuator health**: `http://localhost:1000/actuator/health`

**Run tests**
```bash
mvn test                 # unit + component tests
mvn verify                # full suite incl. Testcontainers e2e; enforces 85% JaCoCo coverage and the PMD gate
```

---

## Database

Schema is external and version-controlled as plain SQL (`src/main/resources/ddl.sql`, `dml.sql`) — Hibernate's `ddl-auto` is `none`, and there is no Flyway/Liquibase migration runner. Apply `ddl.sql` manually against a fresh database.

**Tables**

| Table | Purpose |
|---|---|
| `dead_letter_process` | Outbound calls that exhausted their retry budget, kept with the original request/response for manual or scheduled replay |
| `system_properties` | DB-backed configuration: currency fractions, routing/response-code mappings, and JSLT request/response templates, keyed by `group_id` + `property_id` |
| `event_logs` | Per-request audit trail (method, path, payload, response code) written after every non-ignored HTTP request |

**Time-sortable primary key on `event_logs`**
`EventLog.id` uses a TSID (`@TimeSeriesId`) instead of a database sequence — a lexically sortable, roughly time-ordered string ID generated in the application, avoiding both sequence round-trips and the index-locality problems of a random UUID on a high-write audit table.

---

## License

Copyright (C) 2026 nantaaditya

This project is dual-licensed:

- **Open source — [GNU AGPL-3.0](LICENSE).** Free to use and modify, including commercially, as long as any modified version you distribute **or run as a network service** is released with its full source under the AGPL-3.0.
- **Commercial license.** Companies and for-profit users who want to keep their modifications private (closed source) need a paid license. Pricing is per agreement — see [COMMERCIAL.md](COMMERCIAL.md) for how to request a quote.
