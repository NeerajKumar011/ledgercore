# LedgerCore Agent Report

## Current status
Phase 6C (OpenAPI docs, Actuator/Prometheus metrics, and MIT LICENSE) COMPLETED & VERIFIED.
All 220 tests passing (`0` failures, `0` errors, `0` skipped; `03:55 min`). V1-V11 and contract files untouched.

## Open issues
- Local `.env` must be updated by the user to remove `JWT_SECRET` and set `JWT_PRIVATE_KEY_PATH=keys/jwt-private.pem` and `JWT_PUBLIC_KEY_PATH=keys/jwt-public.pem` after running `java scripts/GenerateJwtKeys.java`.
- SentinelPay cannot see token revocation (logout-all, disable, or role change) until the short-lived access token expires (<= 15 minutes).

## Manual actions needed from the human
1. Run `java scripts/GenerateJwtKeys.java` to create `keys/jwt-private.pem` and `keys/jwt-public.pem`.
2. Update `.env` to remove `JWT_SECRET` and add `JWT_PRIVATE_KEY_PATH=keys/jwt-private.pem` and `JWT_PUBLIC_KEY_PATH=keys/jwt-public.pem`.
3. Review changes and commit/push when ready.

## Log

### Phases 0-1 summary — Verification, Database Setup & Domain Foundation (2026-11-14)
- **Status:** COMPLETED on `main` (commit `8cedc26` & Phase 1). Stack: Java 25, Boot 4.1.2, Hibernate 7, Flyway `V1__init_schema.sql` (immutable trigger), `Money`, entities & tests.

### Phases 2-4A summary — Transfer Engine, Bookkeeping, Concurrency, REST API (2026-11-15 to 2026-11-23)
- **Status:** COMPLETED & VERIFIED.
- **Branches:** [corrected] Branch `phase-2c-concurrency` does NOT exist in repo (only `main`, `phase-3a-rest-api`, `phase-4c-audit`).
- **Inaccuracies Corrected in this Entry:**
  1. Transfer Engine (`V2__ledger_hardening.sql`): Pessimistic locks, deterministic UUID ordering. [corrected] Lock timeout default is 3s (`ledgercore.transfer.lock-timeout:3s`), NOT 5s.
  2. Bookkeeping (`V3__system_accounts_and_journal_balance.sql`): [corrected] Trigger `ledger_entries_check_journal_balance()` checks 2 entries (DEBIT/CREDIT) equal amount/currency (not sum=0). [corrected] System funding accounts named `SYSTEM-FUNDING-<CCY>`. [corrected] Removed false reversal/compensation feature claim.
  3. Concurrency: [corrected] Concurrency tests use 200 and 500 transfers (not 100). [corrected] Removed false connection pool saturation test claim.
  4. REST API (`V4__ledger_statement_index.sql`): Controllers on `/api/v1`, `amountMinor`, RFC 9457 `ProblemDetail`, `X-Request-Id`.

### Entry 14 — Phase 2C-FIX — Truthfulness, Evidence & Hardening — 2026-11-23
- **Status:** DONE. Added RULE 10 to `docs/AGENT_RULES.md` (reports quote verbatim; descriptions from reading source). Corrected tests 5a–5i in `TransferConcurrencyIntegrationTest`. 101 tests passed.

### Entry 15 — Phase 4, Step A: Authentication & Authorization (JWT) — 2026-11-23
- **Status:** COMPLETED. Security starters added. `V5__users.sql`: `users` table, `owner_user_id` FK. HS256 JWT, timing parity dummy BCrypt. 130 tests passed.

### Entry 16 — Phase 4A-FIX — Security Defects Remediated — 2026-11-25
- **Status:** COMPLETED. Loopback DB port `127.0.0.1:${DB_PORT:-5432}:5432`, per-user SHA-256 idempotency key scoping, BCrypt outside DB tx, error sanitization, concealed SYSTEM IDs. 136 tests passed.

### Entry 17 — Phase 4, Step B: Refresh Tokens, Revocation & Throttling — 2026-11-26
- **Status:** COMPLETED. `V6__refresh_tokens_and_lockout.sql`: SHA-256 token hash, family rotation, theft auto-revocation, progressive lockout with timing parity, IP rate limiting. 151 tests passed.

### Entry 18: Phase 4, Step C — Tamper-Evident Audit Log, Hash Chaining & Hardening
- **Date / Commit:** 2026-11-28 (Working tree on branch `phase-4c-audit`)
- **Author:** Antigravity (Phase 4 Step C implementation)
- **Goal:** Implement tamper-evident audit log with SHA-256 hash chaining, database immutability triggers, advisory lock serialization, dual propagation, streaming verification in REPEATABLE READ.
- **Schema Changes (`src/main/resources/db/migration/V7__audit_log.sql`):**
  - Table `audit_events`:
    - `seq BIGINT PRIMARY KEY` (line 30)
    - `id UUID NOT NULL UNIQUE` (line 31)
    - `occurred_at TIMESTAMPTZ NOT NULL` (line 32)
    - `actor_user_id UUID NULL` (line 33)
    - [corrected] `actor_role VARCHAR(10) NULL` (line 34, was `VARCHAR(20)`)
    - [corrected] `action VARCHAR(40) NOT NULL` (line 35, was `VARCHAR(64)`)
    - [corrected] `outcome VARCHAR(10) NOT NULL CONSTRAINT audit_events_outcome_chk CHECK (outcome IN ('SUCCESS', 'FAILURE', 'DENIED'))` (lines 36-37, was `VARCHAR(20)`)
    - [corrected] `target_type VARCHAR(20) NULL` (line 38, was `VARCHAR(32)`)
    - [corrected] `target_id VARCHAR(64) NULL` (line 39, was `UUID`)
    - `request_id VARCHAR(64) NULL` (line 40)
    - `client_ip VARCHAR(45) NULL` (line 41)
    - [corrected] `details JSONB NULL` (line 42, was `JSONB NOT NULL DEFAULT '{}'`)
    - `prev_hash CHAR(64) NOT NULL` (line 43)
    - `row_hash CHAR(64) NOT NULL` (line 44)
  - [corrected] Indexes: `idx_audit_events_occurred_at` (line 47), `idx_audit_events_action` (line 48), `idx_audit_events_actor` (line 49) [corrected: previously misreported with `_idx` suffix].
  - Immutability Triggers: `audit_events_prevent_update_or_delete` (line 62) and `audit_events_prevent_truncate` (line 75).
  - [corrected] Hardening: `idx_refresh_tokens_expires_at` (line 10), `users_failed_login_count_chk` (line 13, was `users_failed_login_count_non_negative`), `refresh_tokens_expires_after_created_chk` (line 16, was `refresh_tokens_expires_after_created`), `refresh_tokens_replaced_by_fkey` with `ON DELETE SET NULL` (lines 23-24).
- **Verification Evidence (Rule 10 Verbatim Outputs):**
  - Full Test Suite: `Tests run: 169, Failures: 0, Errors: 0, Skipped: 0` (`BUILD SUCCESS`).
  - Flyway Migration Immutability: `git diff -- V1..V6` output completely empty (0 modifications).
- **Inaccuracies Corrected in this Entry:**
  - `actor_role`: corrected from `VARCHAR(20)` to `VARCHAR(10) NULL` (`V7__audit_log.sql` line 34).
  - `action`: corrected from `VARCHAR(64)` to `VARCHAR(40) NOT NULL` (`V7__audit_log.sql` line 35).
  - `outcome`: corrected from `VARCHAR(20)` to `VARCHAR(10) NOT NULL` with check constraint `audit_events_outcome_chk` (`V7__audit_log.sql` lines 36-37).
  - `target_type`: corrected from `VARCHAR(32)` to `VARCHAR(20) NULL` (`V7__audit_log.sql` line 38).
  - `target_id`: corrected from `UUID` to `VARCHAR(64) NULL` (`V7__audit_log.sql` line 39).
  - `details`: corrected from `JSONB NOT NULL DEFAULT '{}'` to `JSONB NULL` (`V7__audit_log.sql` line 42).
  - Index names: corrected from `..._idx` to `idx_audit_events_occurred_at`, `idx_audit_events_action`, `idx_audit_events_actor` (`V7__audit_log.sql` lines 47-49).
  - Constraint names: corrected from `users_failed_login_count_non_negative` and `refresh_tokens_expires_after_created` to `users_failed_login_count_chk` and `refresh_tokens_expires_after_created_chk` (`V7__audit_log.sql` lines 13, 16).

---

### Entry 19: Phase 4, Step D — Auth Code Review Fixes — 2026-11-28
- **Status:** COMPLETED. Normalized decoded URL paths in `RateLimitingFilter` and `SecurityHeadersFilter`, keyed IPv6 on `/64`, evicted oldest window entries, made refresh rotation atomic in `AuthService`, and removed raw emails from exceptions/logs. 175 tests passed.

### Entry 20: Phase 5, Step A — Transactional Outbox & Kafka Relay — 2026-11-28
- **Status:** COMPLETED. Added `V8__outbox.sql`, `TransferEventFactory` (`TransferCompleted` v1), `OutboxRelay` (`SKIP LOCKED` poller -> `ledgercore.transfers.v1`), `OutboxPurgeService`, `ReconciliationService` Check E, and `apache/kafka:3.8.0` in `docker-compose.yml`. 184 tests passed.

### Entry 21: Phase 5A-Fix — Code Review Hardening, Concurrency Deadlock & Pool Starvation Elimination, Fail-Open Auth, and Outbox Hardening
- **Date & Time:** 2026-11-29 01:28:08 UTC+5:30
- **Phase:** Phase 5A-Fix (Review Remediations)
- **Status:** Complete (Zero Errors, Zero Failures, 197 Tests Passing)
- **Approved Dependencies Added:** None.

- **Tasks Completed & Architecture Changes:**
  1. **Deadlock Elimination (Task 1):**
     - Root Cause: `AccountService.openAccount` acquired advisory lock `pg_advisory_xact_lock` before `deposit()` acquired funding account row lock (`SELECT FOR UPDATE`), while standard `deposit()` acquired row lock first and advisory lock second (inverted order).
     - **Verbatim Error Output (Before Fix):**
       ```text
       ERROR: deadlock detected
         Detail: Process 98 waits for ExclusiveLock on advisory lock [16384,1977209258,2482603016,1]; blocked by process 87.
       Process 87 waits for ShareLock on transaction 834; blocked by process 92.
       Process 92 waits for ShareLock on transaction 836; blocked by process 98.
       org.springframework.dao.CannotAcquireLockException: JDBC exception executing SQL [ERROR: deadlock detected] Where: while locking tuple (2,9) in relation "accounts"
       ```
     - Fix: Rule **"all row locks first, audit advisory lock last"**. Moved `recordAdmin("ACCOUNT_OPENED")` to end of `openAccount`. Verified via `AccountServiceDeadlockTest` (30 concurrent openAccount with deposit + 30 concurrent deposits 3x -> 0 deadlocks).
  2. **Connection Pool Starvation Elimination (Task 2):**
     - Root Cause: `AuthService` refresh reuse, logout, and logoutAll called `recordAuth` (`REQUIRES_NEW`) inside outer `transactionTemplate` block, holding one pool connection while awaiting another.
     - **Verbatim Error Output (Before Fix):**
       ```text
       PoolStarvationTest.testConcurrentLogoutAndLogoutAllPoolStarvation:90 Errors occurred due to pool exhaustion: [org.springframework.transaction.CannotCreateTransactionException: Could not open JPA EntityManager for transaction, ...]
       ```
     - Fix: Moved `recordAuth` in `AuthService` after `transactionTemplate` commit. Verified via `PoolStarvationTest` (2-conn pool, 10 concurrent threads -> 0 timeouts).
  3. **True Fail-Open Authentication Audit (Task 3):**
     - Root Cause: `@Transactional(REQUIRES_NEW)` on `recordAuth` marked outer transaction rollback-only on commit-time insert failure.
     - **Verbatim Error Output (Before Fix):**
       ```text
       AuditFailOpenTest.testFailOpenAuthAndFailClosedAdmin:67 » UnexpectedRollback Transaction silently rolled back because it has been marked as rollback-only
       ```
     - Fix: Programmatic `TransactionTemplate(REQUIRES_NEW)` inside try/catch. Commit exceptions caught and logged at ERROR (no secrets/passwords/emails), returning `null` (fail-open), while `recordAdmin` throws (fail-closed).
  4. **Bounded Memory Streaming Verification (Task 4):**
     - Added `entityManager.clear()` after each batch under `REPEATABLE_READ` in `AuditService.verifyChain()`. Verified via `AuditBoundedMemoryIntegrationTest` (20,000 synthetic events in < 30s, peak entity count <= 1,000).
  5. **Component Decoupling (Task 5):**
     - Removed `@Autowired(required = false)` and `if (service != null)` checks for `AuditService`, `OutboxEventRepository`, and `TransferEventFactory`. `ledgercore.outbox.enabled=false` disables relay only; outbox writes remain active (`OutboxDisabledIntegrationTest`).
  6. **Outbox Hardening & Quarantine (Task 6):**
     - `V9__audit_v2_and_outbox_hardening.sql`: unique partial index `idx_outbox_events_transfer_completed_unique ON outbox_events(aggregate_id) WHERE event_type = 'TransferCompleted'`, `chk_outbox_events_attempts`, `quarantined_at` column, and trigger updates.
     - `OutboxRelay`: after `maxAttempts` (default 10) failures, sets `quarantined_at`, logs ERROR with event ID only, and skips from future polls. Endpoint: `GET /api/v1/admin/outbox/status`. Named volume `kafka_data:/var/lib/kafka/data` in `docker-compose.yml`.
  7. **Audit Canonicalization v2 & HMAC Pseudonymization (Task 7):**
     - Length-prefixed encoding `<len>:<val>` with `"v2"` prefix in `AuditCanonicalizer`. HMAC-SHA256 email pseudonym (first 16 hex chars via `Locale.ROOT`). Startup fail-fast: requires `AUDIT_HMAC_KEY` >= 32 bytes (throws without printing key). V9 adds `hash_version SMALLINT NOT NULL DEFAULT 1`; `verifyChain` validates v1 and v2 rows respectively.
  8. **Rate Limiter Polish (Task 8):**
     - `decodePathPercent` decodes `%XX` hex sequences while preserving `+`. Batch eviction evicts oldest 10% entries in a single pass.
  9. **Documentation Updates (Tasks 9 & 10):**
     - Corrected Entry 18 schema citing `V7__audit_log.sql`. Updated `docs/SECURITY.md`, `docs/EVENTS.md`, `docs/FORENSICS.md`.

- **Verification Evidence (Rule 10 Verbatim Outputs):**
  1. **Full Test Suite (`.\mvnw.cmd test` WITHOUT `JAVA_TOOL_OPTIONS`):**
     ```text
     [INFO] Results:
     [INFO] 
     [INFO] Tests run: 197, Failures: 0, Errors: 0, Skipped: 0
     [INFO] 
     [INFO] ------------------------------------------------------------------------
     [INFO] BUILD SUCCESS
     [INFO] ------------------------------------------------------------------------
     [INFO] Total time:  03:50 min
     [INFO] Finished at: 2026-11-29T01:28:08+05:30
     [INFO] ------------------------------------------------------------------------
     ```
  2. **Flyway Migration Immutability Check (`V1` through `V8`):**
     - Command: `git diff --name-only`
     - Output confirms zero modifications to `V1__init_schema.sql` through `V8__outbox.sql`; schema changes reside exclusively in `V9__audit_v2_and_outbox_hardening.sql`.
  3. **Docker Compose Service Verification:**
     - Output of `docker compose config --services`:
       ```text
       db
       kafka
       ```
     - Output of `docker compose ps`:
       ```text
       NAME      IMAGE     COMMAND   SERVICE   CREATED   STATUS    PORTS
       ```

---

### Entry 22: Phase 5C-LC — LedgerCore <-> SentinelPay Contract & Integration Prep
- **Date & Time:** 2026-12-23 10:38:27 UTC+5:30
- **Phase:** Phase 5C-LC
- **Status:** Complete (202 Tests Passing, 0 Failures, 0 Errors)
- **Changes:**
  - `docs/samples/transfer-completed-transfer.json`, `docs/samples/transfer-completed-deposit.json`, `docs/samples/CHECKSUMS.txt`, `docs/samples/README.md`: Golden `TransferCompleted` v1 contract samples and SHA-256 checksums.
  - `TransferEventFactory` & `TransferEventContractTest`: Fixed-id/fixed-clock overload and strict JSON/key contract test.
  - `scripts/demo-burst.ps1`: PowerShell 5.1 demo script (normal, 6x burst, >1,000,000 minor-unit transfer) using env vars only.
  - `docs/INTEGRATION.md`: Manual end-to-end runbook and Windows PowerShell pitfalls.
  - `.env.example` & `AuditService` + `AuditHmacKeyStartupFailureTest`: `DB_PORT` 5433 note and rejection of dummy `AUDIT_HMAC_KEY` outside `test` profile.
  - `docs/phases/5C-LC_LOG.md`: Phase log.
- **Verification (`.\mvnw.cmd test` WITHOUT `JAVA_TOOL_OPTIONS`):**
  ```text
  [INFO] Tests run: 202, Failures: 0, Errors: 0, Skipped: 0
  [INFO] BUILD SUCCESS
  [INFO] Total time:  03:15 min
  ```

---

### Entry 23: Phase 5D-LC — Asymmetric RS256 JWT, JWKS & ANALYST Role
- **Date & Time:** 2026-12-23 17:34:15 UTC+5:30
- **Phase:** Phase 5D-LC
- **Status:** Complete (209 Tests Passing, 0 Failures, 0 Errors)
- **Changes:**
  - `JwtService` & `SecurityConfig`: Replaced HS256 with RS256 (`JWT_PRIVATE_KEY_PATH` / `JWT_PUBLIC_KEY_PATH`, >= 2048-bit RSA check, <= 15m expiration check, `iss=ledgercore`, `aud=["ledgercore","sentinelpay"]`, stable JWK thumbprint `kid`, `SignatureAlgorithm.RS256` + timestamp/issuer/audience validators). Kept per-request `token_version`/`enabled`/DB `role` check.
  - `JwksController`: Public `GET /.well-known/jwks.json` returning only the public RSA JWK (`kty`, `e`, `use`, `kid`, `alg`, `n`).
  - `scripts/GenerateJwtKeys.java` & `.gitignore`: Generates 2048-bit RSA PEM pair into `keys/`, refusing to overwrite; `keys/` and `*.pem` ignored.
  - `V10__analyst_role.sql`, `Role`, `UserRepository`, `AuthService`, `AdminUserController`, `ChangeUserRoleRequest`, `AccountOwnershipPolicy`, `AccountController`: Added `ANALYST` role, `PUT /api/v1/admin/users/{id}/role` (between `CUSTOMER` and `ANALYST` only, bumps `token_version`, audited as `USER_ROLE_CHANGED`), and denied `ANALYST` on other users' accounts, deposits, and admin endpoints.
  - `.env.example`, `application.properties`, `docs/API.md`, `docs/SECURITY.md`, `docs/INTEGRATION.md`: Removed `JWT_SECRET`, documented RS256/JWKS/ANALYST and SentinelPay revocation window.
  - `TestcontainersConfiguration`, `JwtSecretStartupFailureTest`, `AuthSecurityIntegrationTest`, `JwksAndAnalystIntegrationTest`: Adapted for RS256 with temporary test keys and added tests for HS256 public-key confusion, wrong audience, JWKS public-only fields, role change revocation/audit, and ANALYST restrictions.
- **Verification (`.\mvnw.cmd test` WITHOUT `JAVA_TOOL_OPTIONS`):**
  ```text
  [INFO] Tests run: 209, Failures: 0, Errors: 0, Skipped: 0
  [INFO] BUILD SUCCESS
  [INFO] Total time:  04:10 min
  ```

---

### Entry 24: Phase 5F-LC — Freeze Accounts on AlertBlocked — 2026-12-25
- **Date & Time:** 2026-12-25 22:58:17 UTC+5:30
- **Phase:** Phase 5F-LC
- **Status:** Complete (213 Tests Passing, 0 Failures, 0 Errors, 0 Skipped)
- **Changes:**
  - `V11__processed_decision_events.sql` & `ProcessedDecisionEventRepository`: Idempotency table keyed by `event_id` (`ON CONFLICT DO NOTHING`) in the same transaction as account freeze.
  - `KafkaConfig` & `AlertBlockedConsumer`: `@KafkaListener` on `sentinelpay.decisions.v1` (`ledgercore-freeze`, `auto-offset-reset=earliest`, `AckMode.RECORD`, `ledgercore.freeze.enabled=true`), validates `schemaVersion=1`, `eventType=AlertBlocked`, UUID fields; routes invalid/unknown messages immediately to `sentinelpay.decisions.v1.dlt`; retries transient errors with `FixedBackOff(500ms, 3)`.
  - Locks account via `findByIdForUpdate`, freezes only `CUSTOMER` + `ACTIVE` (`SYSTEM`, `FROZEN`, `CLOSED` are logged no-ops), audits `ACCOUNT_FROZEN` in the same transaction (account lock first, audit lock last).
  - `AdminAccountController` & `AccountService.unfreezeAccount`: Admin-only `POST /api/v1/admin/accounts/{id}/unfreeze` (`404` unknown/`SYSTEM`, `409` if not `FROZEN`), audited `ACCOUNT_UNFROZEN`.
  - `.gitattributes`: `src/test/resources/contract/* text eol=lf`.
  - `AlertBlockedFreezeIntegrationTest`: Verified contract checksum, freeze + duplicate deduplication, `SYSTEM` no-op, DLT routing, frozen transfer `FAILED` + unchanged balances, unfreeze, `403`/`404`/`409`, and post-unfreeze redelivery no-op.
  - Updated `docs/API.md`, `docs/EVENTS.md`, `docs/SECURITY.md`, and `docs/phases/5F_LC_LOG.md`.
- **Verification (`.\mvnw.cmd test` WITHOUT `JAVA_TOOL_OPTIONS`):**
  ```text
  [INFO] Tests run: 213, Failures: 0, Errors: 0, Skipped: 0
  [INFO] BUILD SUCCESS
  [INFO] Total time:  04:04 min
  ```

---

### Entry 25: Phase 5F-LC-FIX — Transient DB Retry Hardening & Clean Surefire Shutdown
- **Date & Time:** 2026-12-25 23:19:33 UTC+5:30
- **Phase:** Phase 5F-LC-FIX
- **Status:** Complete (217 Tests Passing, 0 Failures, 0 Errors, 0 Skipped; clean JVM exit)
- **Changes:**
  - `KafkaConfig`: Added `setBackOffFunction` with `resolveFreezeBackOff` / `isTransientDatabaseException` (traverses causal chains for connection failures, lock timeouts, transaction creation failures, and transient SQLStates) using unlimited `ExponentialBackOff` (`maxInterval=30s`), immediate DLT for invalid/unknown decisions, and `FixedBackOff(500ms, 3)` for other unexpected errors.
  - `FreezeErrorHandlerTest` & `AlertBlockedTransientRetryIntegrationTest`: Verified exception classification and >4 transient failures (5 failures) recovering on attempt 6 with 1 `ACCOUNT_FROZEN` audit row and nothing in DLT.
  - `TestcontainersConfiguration`: Added `destroyMethod = ""` on shared container beans and bounded Kafka/lifecycle shutdown timeouts (`request.timeout.ms=1000`, `delivery.timeout.ms=2000`, `timeout-per-shutdown-phase=2s`), eliminating the 30s Surefire `System.exit(0)` kill.
- **Verification (`.\mvnw.cmd test` WITHOUT `JAVA_TOOL_OPTIONS`):**
  ```text
  [INFO] Tests run: 217, Failures: 0, Errors: 0, Skipped: 0
  [INFO] BUILD SUCCESS
  [INFO] Total time:  03:35 min
  ```

---

### Entry 26: Phase 6A — GitHub Actions CI
- **Date & Time:** 2026-12-26 00:03:36 UTC+5:30
- **Phase:** Phase 6A
- **Status:** Complete locally (awaiting push for remote GitHub Actions verification)
- **Changes:**
  - `.github/workflows/ci.yml`: Runs `./mvnw -B test` on `ubuntu-latest` with Temurin 25 and Maven cache on `push` to `main` and `pull_request` (no `dashboard/` exists in repo).
  - `TestcontainersConfiguration`: Generates a throwaway 32-byte `AUDIT_HMAC_KEY` alongside temporary 2048-bit RSA keys so tests pass without `.env` or `keys/`.
  - `.gitattributes` & `README.md`: Enforced `mvnw text eol=lf` (`mvnw` verified 0 CRLF, mode `100644`) and added CI badge.
  - `docs/phases/6A_LOG.md`: Phase log with manual steps (`git update-index --chmod=+x mvnw`).
- **Verification (`-Dspring.config.import=` no-`.env` simulation):**
  ```text
  [INFO] Tests run: 4, Failures: 0, Errors: 0, Skipped: 0
  [INFO] BUILD SUCCESS
  ```

---

### Entry 27: Phase 6A-FIX — Testcontainers Lifecycle, Context Cache Bound & Order-Independent CI
- **Date & Time:** 2026-12-27 09:14:01+05:30
- **Phase:** Phase 6A-FIX
- **Status:** Complete (217/217 passing in default, reversealphabetical, and random orders; clean JVM exit)
- **Changes:**
  - `TestcontainersConfiguration`: Replaced `@ServiceConnection` container beans with `DynamicPropertyRegistrar` (`spring.datasource.*`, `spring.kafka.bootstrap-servers`) so Spring context close/eviction never stops shared containers (only Ryuk stops them on exit); bounded scheduler/Kafka shutdown timeouts.
  - `pom.xml`: Added `-Dspring.test.context.cache.maxSize=4` in Surefire `argLine` to prevent `FATAL: sorry, too many clients already`.
  - `KafkaConfig`: Set `shutdownTimeout(2000L)` on `freezeKafkaListenerContainerFactory`.
  - `TransactionalOutboxKafkaIntegrationTest`: Used `TestcontainersConfiguration.getSharedKafka()` and drained `pollRecords` to topic tail so prior tests' events don't mask new events.
  - `docs/phases/6A_FIX_LOG.md`: Added phase log.
- **Verification (`.\mvnw.cmd test` WITHOUT `JAVA_TOOL_OPTIONS`):**
  - Default: `Tests run: 217, Failures: 0, Errors: 0, Skipped: 0` (`03:28 min`)
  - Reverse alphabetical: `Tests run: 217, Failures: 0, Errors: 0, Skipped: 0` (`03:23 min`)
  - Random (seed `1064137209731800`): `Tests run: 217, Failures: 0, Errors: 0, Skipped: 0` (`03:17 min`)

---

### Entry 28: Phase 6B — Portfolio README
- **Date & Time:** 2026-12-27 09:40:00+05:30
- **Phase:** Phase 6B
- **Status:** Complete (docs only; no code or workflow changes)
- **Changes:**
  - `README.md`: Rewritten for a recruiter audience with CI badge, overview, LedgerCore <-> SentinelPay connection, Mermaid sequence diagram, tech stack, key design decisions, exact Windows run steps, test instructions, `docs/images/` screenshots checklist, known limitations, and links to both repositories (`NeerajKumar011/ledgercore` and `NeerajKumar011/SentinelPay`).
  - `docs/phases/6B_LOG.md`: Added phase log recording modified files, verified claims, unverified items, and manual screenshot/commit steps.

---

### Entry 29: Phase 6C — OpenAPI, Prometheus Metrics & MIT License
- **Date & Time:** 2026-12-27 11:13:00+05:30
- **Phase:** Phase 6C
- **Status:** Complete (`220/220` tests passing)
- **Changes:**
  - `pom.xml`: Added `io.micrometer:micrometer-registry-prometheus` and `org.springdoc:springdoc-openapi-starter-webmvc-ui:3.3.1`.
  - `OpenApiConfig.java`, `application.properties`: Added OpenAPI 3 config, disabled by default (`springdoc.api-docs.enabled=false`, `springdoc.swagger-ui.enabled=false`).
  - `SecurityConfig.java`, `GlobalExceptionHandler.java`: Exposed `health,prometheus,metrics` with `/actuator/**` restricted to `ROLE_ADMIN` (`/actuator/health` remains public), and mapped `NoResourceFoundException` to `404`.
  - `TransferService.java`, `AlertBlockedConsumer.java`, `OutboxRelay.java`: Added Micrometer counters (`ledgercore.transfers.total`, `ledgercore.decisions.consumed.total`, `ledgercore.freezes.total`, `ledgercore.outbox.published.total`, `ledgercore.outbox.quarantined.total`).
  - `LICENSE`: Added MIT License under `Neeraj Kumar`.
  - `ObservabilityIntegrationTest.java`, `OpenApiEnabledIntegrationTest.java`: Added 3 integration tests covering Actuator RBAC, Prometheus counters, and OpenAPI disabled/enabled states.
  - `README.md`, `docs/phases/6C_LOG.md`: Documented tested features and recorded verification output.
- **Verification (`.\mvnw.cmd test "-DADMIN_EMAIL=" "-DADMIN_PASSWORD="`, `$env:JAVA_TOOL_OPTIONS = ""`):**
  - `Tests run: 220, Failures: 0, Errors: 0, Skipped: 0`, `BUILD SUCCESS`, `Total time: 03:55 min`.
