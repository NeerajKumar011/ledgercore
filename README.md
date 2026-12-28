# LedgerCore

[![CI](https://github.com/NeerajKumar011/ledgercore/actions/workflows/ci.yml/badge.svg)](https://github.com/NeerajKumar011/ledgercore/actions/workflows/ci.yml)

**LedgerCore** is a double-entry financial ledger and identity service built with Java 25, Spring Boot 4.1.2, PostgreSQL 18, and Apache Kafka. It serves as the transactional system of record in a two-service portfolio architecture alongside **[SentinelPay](https://github.com/NeerajKumar011/SentinelPay)** (a fraud-detection and analyst triage service).

- **LedgerCore repository:** https://github.com/NeerajKumar011/ledgercore
- **SentinelPay repository:** https://github.com/NeerajKumar011/SentinelPay

---

## What LedgerCore Does

- **Double-entry bookkeeping:** Every transfer and deposit creates balanced debit and credit rows in an append-only `ledger_entries` table using `BIGINT` minor units (no floating-point arithmetic), enforced by both application logic and a deferred PostgreSQL trigger (`ledger_entries_check_journal_balance()`).
- **Concurrency & idempotency:** Account rows are locked with `SELECT ... FOR UPDATE` in deterministic UUID order (preventing deadlocks) with a configurable lock timeout (`3s` default). Mutating endpoints require an `Idempotency-Key` header, scoped per caller via SHA-256 (`callerUserId|clientKey`) to prevent cross-user key collisions and detect payload mismatches (`409 Conflict`).
- **Authentication & JWKS identity provider:** Issues short-lived RS256 JWTs (`<= 15m`, `iss=ledgercore`, `aud=["ledgercore", "sentinelpay"]`) and publishes public keys at `GET /.well-known/jwks.json`. Supports opaque SHA-256-hashed refresh tokens with rotation and reuse-detection family revocation, instant local access-token revocation via `token_version`, per-IP rate limiting, and progressive account lockout.
- **Tamper-evident audit log:** Security and admin actions are recorded in `audit_events` using an insert-only PostgreSQL trigger, a `pg_advisory_xact_lock`-serialized SHA-256 hash chain (v2 length-prefixed canonical encoding), and HMAC-SHA256 email pseudonyms (`AUDIT_HMAC_KEY`), with streaming verification at `GET /api/v1/admin/audit/verify`.
- **Transactional outbox & automated freeze consumer:** Completed transfers are written to `outbox_events` in the same database transaction as the ledger entries and relayed at-least-once to Kafka (`ledgercore.transfers.v1`). LedgerCore also consumes `AlertBlocked` decisions from `sentinelpay.decisions.v1` to idempotently freeze flagged customer accounts.

---

## How LedgerCore and SentinelPay Connect

LedgerCore is the **system of record** (accounts, balances, transfers, RS256 token issuance, and account freezing). **SentinelPay** is a separate service that validates LedgerCore JWTs via JWKS, consumes transfer events from Kafka, evaluates fraud rules (such as velocity and high-value thresholds), surfaces alerts in a polling analyst dashboard, and publishes analyst block decisions back to Kafka.

```mermaid
sequenceDiagram
    autonumber
    actor Customer
    participant LC as LedgerCore (PostgreSQL + OutboxRelay)
    participant K as Apache Kafka
    participant SP as SentinelPay (Fraud Engine + MongoDB)
    actor Analyst

    Customer->>LC: POST /api/v1/transfers (RS256 JWT + Idempotency-Key)
    LC->>LC: Lock accounts in UUID order, write balanced ledger_entries + outbox_events (1 tx)
    LC-->>Customer: 201 Created (COMPLETED)
    LC->>K: OutboxRelay publishes TransferCompleted v1 -> ledgercore.transfers.v1
    K->>SP: Consume TransferCompleted v1
    SP->>SP: Evaluate fraud rules (velocity, high-value) -> store alert in MongoDB
        Analyst->>SP: Dashboard polls alerts, then Analyst clicks BLOCK
    SP->>K: Publish AlertBlocked v1 -> sentinelpay.decisions.v1
    K->>LC: AlertBlockedConsumer consumes decision (group: ledgercore-freeze)
    LC->>LC: Insert processed_decision_events, freeze CUSTOMER/ACTIVE account, audit ACCOUNT_FROZEN
```

---

## Tech Stack

| Layer | Technology |
| --- | --- |
| Language & Runtime | Java 25, Maven Wrapper (`mvnw.cmd` / `./mvnw`) |
| Framework | Spring Boot `4.1.2` (`web`, `data-jpa`, `flyway`, `validation`, `security`, `oauth2-resource-server`, `kafka`, `actuator`) |
| Database & Migrations | PostgreSQL `18`, Flyway (`V1` through `V11`) |
| Messaging | Apache Kafka `3.8.0` (single-node KRaft in Docker Compose), Spring Kafka |
| Security & Auth | Spring Security 7, Nimbus RS256 JWT + JWKS, BCrypt, SHA-256 refresh tokens, HMAC-SHA256 audit pseudonyms |
| Testing | JUnit 5, Spring Boot Test, Testcontainers `2.0.5` (`postgresql`, `kafka`), Maven Surefire `3.5.6` |

---

## Key Design Decisions

1. **Monolithic system of record + companion fraud service:** LedgerCore itself is a modular monolith backed by a single PostgreSQL database; it pairs with SentinelPay over asynchronous Kafka events rather than synchronous cross-service RPCs.
2. **At-least-once delivery with idempotent consumers:** `OutboxRelay` guarantees at-least-once publishing (`acks=all`, idempotent producer, `FOR UPDATE SKIP LOCKED`, quarantine after 10 failures). Both SentinelPay and LedgerCore's `AlertBlockedConsumer` (`processed_decision_events` keyed by `eventId`) deduplicate on `eventId`.
3. **Database-enforced invariants:** `BIGINT` minor units, deferred balance-check triggers on `ledger_entries`, and `BEFORE UPDATE OR DELETE / TRUNCATE` immutability triggers on `ledger_entries`, `audit_events`, and `outbox_events` ensure data integrity even below the JPA layer.
4. **Lock ordering rule:** All business row locks (`SELECT ... FOR UPDATE` in ascending UUID order) are acquired **before** the global audit advisory lock (`pg_advisory_xact_lock`) to prevent lock-order deadlocks.
5. **Dual-speed revocation model:** Inside LedgerCore, `token_version` and `enabled` are checked against PostgreSQL on every authenticated request for instant revocation. Downstream services like SentinelPay validate tokens statelessly via `/.well-known/jwks.json`, so revocation propagates there only when the short-lived access token (`<= 15m`) expires.
6. **Externalized audit anchoring:** Because an attacker with database write privileges could recompute an entire `audit_events` hash chain, `GET /api/v1/admin/audit/head` exposes the chain head so operators can anchor hashes outside the database.

---

## Running Locally on Windows

### Prerequisites
- **Java 25** (`java -version`)
- **Docker Desktop** (for PostgreSQL 18 and Apache Kafka 3.8.0)
- **Git / PowerShell 5.1+**

### 1. Configure environment variables
Copy `.env.example` to `.env` and fill in your local values (never commit `.env`):

```powershell
Copy-Item .env.example .env
```

Required variables in `.env`:
- `POSTGRES_DB` (default `ledgercore`), `POSTGRES_USER` (default `ledger_user`), `POSTGRES_PASSWORD`
- `DB_HOST` (`localhost`), `DB_PORT` (`5432`, or `5433` if local Postgres already uses `5432`)
- `KAFKA_BOOTSTRAP_SERVERS` (`localhost:9092`)
- `JWT_PRIVATE_KEY_PATH` (`keys/jwt-private.pem`), `JWT_PUBLIC_KEY_PATH` (`keys/jwt-public.pem`)
- `ADMIN_EMAIL`, `ADMIN_PASSWORD` (min 12 chars, max 72 UTF-8 bytes)
- `AUDIT_HMAC_KEY` (at least 32 bytes, must not be the example placeholder)

### 2. Generate RS256 JWT keys
Run the bundled key generator (writes `keys/jwt-private.pem` and `keys/jwt-public.pem`, both gitignored):

```powershell
java scripts/GenerateJwtKeys.java
```

### 3. Start PostgreSQL and Kafka
Run Docker Compose in a **dedicated PowerShell window** (do not load `.env` variables into this shell's environment, so Compose reads `.env` cleanly):

```powershell
docker compose up -d
docker compose ps
```

Wait until both `db` and `kafka` report `healthy`.

### 4. Start LedgerCore
In a second PowerShell window (binds to `127.0.0.1:8081` by default):

```powershell
.\mvnw.cmd spring-boot:run
```

Verify health and JWKS:
```powershell
curl.exe -i http://127.0.0.1:8081/actuator/health
curl.exe -i http://127.0.0.1:8081/.well-known/jwks.json
```

### 5. Trigger sample traffic (optional, for LedgerCore + SentinelPay integration)
See [docs/INTEGRATION.md](docs/INTEGRATION.md) for the full manual run order with SentinelPay. Once both apps are running, set `ADMIN_EMAIL` and `ADMIN_PASSWORD` in a fresh PowerShell window and run:

```powershell
.\scripts\demo-burst.ps1
```

### 6. Observability & OpenAPI Docs (Tested Features)
- **Actuator & Prometheus metrics:** `GET /actuator/health` is public (details hidden). `GET /actuator/prometheus` and `GET /actuator/metrics` require `ROLE_ADMIN` (unauthenticated requests return `401`; non-admin requests return `403`). Domain counters exposed include `ledgercore_transfers_total`, `ledgercore_freezes_total`, `ledgercore_decisions_consumed_total`, `ledgercore_outbox_published_total`, and `ledgercore_outbox_quarantined_total`.
- **OpenAPI / Swagger UI:** Disabled by default (`springdoc.api-docs.enabled=false`, `springdoc.swagger-ui.enabled=false`, returning `404` when authenticated and `401` when unauthenticated). To enable locally, run with:
  ```powershell
  .\mvnw.cmd spring-boot:run "-Dspring-boot.run.arguments=--springdoc.api-docs.enabled=true --springdoc.swagger-ui.enabled=true"
  ```
  When enabled, `/v3/api-docs` and `/swagger-ui/index.html` remain behind authentication.

---

## Running Tests

Tests run against real PostgreSQL 18 and Apache Kafka instances managed by Testcontainers (Docker Desktop must be running). Test RSA keys and `AUDIT_HMAC_KEY` are generated automatically in the test setup—no `.env` or `keys/` directory is required.

On Windows, clear `JAVA_TOOL_OPTIONS` if set in your environment:

```powershell
$env:JAVA_TOOL_OPTIONS = ""
.\mvnw.cmd test
```

---

## Screenshots

> **Note:** Add real screenshots under `docs/images/` using the filenames below.

| File | What to Capture |
| --- | --- |
| `docs/images/ledgercore-startup-health.png` | `docker compose ps` (db & kafka healthy) + `GET /actuator/health` and `GET /.well-known/jwks.json` |
| `docs/images/ledgercore-transfer-outbox.png` | `POST /api/v1/transfers` response + `TransferCompleted` message in `ledgercore.transfers.v1` |
| `docs/images/sentinelpay-alerts-dashboard.png` | SentinelPay analyst dashboard showing velocity/high-value alerts from `demo-burst.ps1` |
| `docs/images/sentinelpay-block-freeze.png` | Analyst clicking **BLOCK** in SentinelPay and LedgerCore account status changing to `FROZEN` + `ACCOUNT_FROZEN` audit event |
| `docs/images/ledgercore-audit-verify.png` | `GET /api/v1/admin/audit/verify` returning `valid: true` |

### Screenshot Checklist for Manual Capture
- [ ] Start Docker Compose (`db` + `kafka`), LedgerCore (`8081`), and SentinelPay (`scripts/run-local.ps1 -Mode shared`).
- [ ] Capture `ledgercore-startup-health.png`.
- [ ] Run `.\scripts\demo-burst.ps1` and capture `ledgercore-transfer-outbox.png` and `sentinelpay-alerts-dashboard.png`.
- [ ] Block the flagged account in SentinelPay, verify the frozen status + `ACCOUNT_FROZEN` audit row in LedgerCore, and capture `sentinelpay-block-freeze.png`.
- [ ] Call `GET /api/v1/admin/audit/verify` as admin and capture `ledgercore-audit-verify.png`.

---

## Known Limitations

- **At-least-once delivery, not distributed exactly-once:** Consumers must deduplicate by `eventId`; a crash between Kafka send and marking `published_at` causes redelivery.
- **Polling dashboard:** SentinelPay's analyst UI polls for alerts rather than using real-time WebSocket/SSE push.
- **No transfer reversal:** LedgerCore supports immutable transfers, deposits, freeze/unfreeze, and reconciliation—there is no automated transfer reversal or compensation workflow.
- **Rule scope:** SentinelPay's fraud rules evaluate velocity and high-value thresholds; there is no geo-velocity detection on real geolocation data.
- **Revocation lag across services:** LedgerCore revokes access tokens immediately via `token_version`, but SentinelPay relies on stateless JWKS validation until the access token expires (up to 15 minutes).
- **Local infrastructure assumptions:** Local Docker Kafka uses unauthenticated `PLAINTEXT` on loopback (anyone able to publish to `sentinelpay.decisions.v1` could trigger freezes). Single-instance `OutboxRelay` is assumed for per-key ordering, and TLS/HSTS termination is expected at a reverse proxy in front of the service.
- **Portfolio / learning project:** This repository is a portfolio engineering project and is **not production-ready** out of the box (e.g., no distributed rate limiter, no automated external audit anchoring).

---

## Further Documentation

- [API Reference](docs/API.md)
- [Security & Threat Model](docs/SECURITY.md)
- [Event Contracts](docs/EVENTS.md)
- [Architecture](docs/ARCHITECTURE.md)
- [Integration Guide (LedgerCore & SentinelPay)](docs/INTEGRATION.md)
- [Audit Forensics Walkthrough](docs/FORENSICS.md)
- [Performance Notes](docs/PERFORMANCE.md)
- [MIT License](LICENSE)
