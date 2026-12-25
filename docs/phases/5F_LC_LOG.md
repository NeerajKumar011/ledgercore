# Phase 5F-LC Log

## 1. Goal & Date
- **Date:** 2026-12-25
- **Goal:** Consume `AlertBlocked` decisions from `sentinelpay.decisions.v1` in LedgerCore to idempotently freeze active `CUSTOMER` accounts, audit `ACCOUNT_FROZEN` / `ACCOUNT_UNFROZEN`, route invalid/unknown decisions to `sentinelpay.decisions.v1.dlt`, and expose admin-only `POST /api/v1/admin/accounts/{id}/unfreeze`.

## 2. Files Created / Modified / Deleted
- `.gitattributes` (modified): Added `src/test/resources/contract/* text eol=lf`.
- `src/main/resources/db/migration/V11__processed_decision_events.sql` (created): Added `processed_decision_events` idempotency table keyed by `event_id` (`UUID PRIMARY KEY`).
- `src/main/java/com/ledgercore/outbox/KafkaConfig.java` (modified): Added `sentinelpay.decisions.v1` and `sentinelpay.decisions.v1.dlt` topics, `freezeConsumerFactory` (String deserializers, `ledgercore-freeze`, `auto-offset-reset=earliest`, `enable.auto.commit=false`), and `freezeKafkaListenerContainerFactory` (`AckMode.RECORD`, `DeadLetterPublishingRecoverer`, `FixedBackOff(500ms, 3)` with non-retryable `NonRetryableDecisionException` and `AccountNotFoundException`).
- `src/main/java/com/ledgercore/freeze/NonRetryableDecisionException.java` (created): Non-retryable exception for malformed JSON, invalid `schemaVersion`/`eventType`, or invalid UUIDs.
- `src/main/java/com/ledgercore/freeze/ProcessedDecisionEventRepository.java` (created): Atomic `INSERT ... ON CONFLICT (event_id) DO NOTHING` via `JdbcClient`.
- `src/main/java/com/ledgercore/freeze/AlertBlockedConsumer.java` (created): `@KafkaListener` on `sentinelpay.decisions.v1` (`autoStartup=${ledgercore.freeze.enabled:true}`) validating payload, locking account via `findByIdForUpdate`, inserting `processed_decision_events`, freezing `CUSTOMER` + `ACTIVE` accounts, and recording `ACCOUNT_FROZEN` in the same transaction.
- `src/main/java/com/ledgercore/account/AccountNotFrozenException.java` (created): Exception mapped to HTTP `409 Conflict`.
- `src/main/java/com/ledgercore/api/error/GlobalExceptionHandler.java` (modified): Mapped `AccountNotFrozenException` to HTTP `409`.
- `src/main/java/com/ledgercore/account/AccountService.java` (modified): Added `unfreezeAccount` using `findByIdForUpdate`, `Account.reactivate()`, and `ACCOUNT_UNFROZEN` audit.
- `src/main/java/com/ledgercore/api/controller/AdminAccountController.java` (created): Admin-only `POST /api/v1/admin/accounts/{id}/unfreeze`.
- `src/main/resources/application.properties` (modified): Added `ledgercore.freeze.enabled=true`.
- `src/test/java/com/ledgercore/freeze/AlertBlockedFreezeIntegrationTest.java` (created): Integration tests for contract sample/checksum, freeze + deduplication, `SYSTEM` no-op, DLT routing, frozen transfer `FAILED` + unchanged balances, unfreeze + `403`/`404`/`409`, and post-unfreeze redelivery no-op.
- `docs/API.md`, `docs/EVENTS.md`, `docs/SECURITY.md`, `docs/AGENT_REPORT.md` (modified): Documented unfreeze endpoint, `sentinelpay.decisions.v1` contract/DLT, and unauthenticated local Kafka freeze risk.
- `docs/phases/5F_LC_LOG.md` (created): This phase log.

## 3. Decisions & Deviations
- `KafkaConfig.freezeConsumerFactory` resolves `bootstrap.servers` from `kafkaTemplate.getProducerFactory().getConfigurationProperties()` (falling back to `spring.kafka.bootstrap-servers`) so Testcontainers `@ServiceConnection` and production `application.properties` both work seamlessly.
- `AlertBlockedConsumer` locks the account with `findByIdForUpdate` before inserting into `processed_decision_events` inside the same `TransactionTemplate`, preserving "account lock first, audit lock last" while ensuring unknown accounts roll back and route to DLT without recording a processed event.
- No tasks were skipped.

## 4. Exact Commands & Real Output
1. Targeted freeze integration tests:
   Command: `$env:JAVA_TOOL_OPTIONS = ""; cd a:\Projects\ledgercore; .\mvnw.cmd test -Dtest="AlertBlockedFreezeIntegrationTest"`
   ```text
   [INFO] Tests run: 4, Failures: 0, Errors: 0, Skipped: 0, Time elapsed: 39.39 s -- in com.ledgercore.freeze.AlertBlockedFreezeIntegrationTest
   [INFO] BUILD SUCCESS
   [INFO] Total time:  01:01 min
   ```
2. Full test suite:
   Command: `$env:JAVA_TOOL_OPTIONS = ""; cd a:\Projects\ledgercore; .\mvnw.cmd test`
   ```text
   [INFO] Results:
   [INFO]
   [INFO] Tests run: 213, Failures: 0, Errors: 0, Skipped: 0
   [INFO]
   [INFO] ------------------------------------------------------------------------
   [INFO] BUILD SUCCESS
   [INFO] ------------------------------------------------------------------------
   [INFO] Total time:  04:04 min
   [INFO] Finished at: 2026-12-25T22:58:17+05:30
   [INFO] ------------------------------------------------------------------------
   ```

## 5. Read-Only Git Output
- `git branch --show-current`:
  ```text
  phase-5f-freeze
  ```
- `git status --short`:
  ```text
   M .gitattributes
   M docs/API.md
   M docs/EVENTS.md
   M docs/SECURITY.md
   M src/main/java/com/ledgercore/account/AccountService.java
   M src/main/java/com/ledgercore/api/error/GlobalExceptionHandler.java
   M src/main/java/com/ledgercore/outbox/KafkaConfig.java
   M src/main/resources/application.properties
  ?? src/main/java/com/ledgercore/account/AccountNotFrozenException.java
  ?? src/main/java/com/ledgercore/api/controller/AdminAccountController.java
  ?? src/main/java/com/ledgercore/freeze/
  ?? src/main/resources/db/migration/V11__processed_decision_events.sql
  ?? src/test/java/com/ledgercore/freeze/
  ?? src/test/resources/
  ```
  *(Plus `docs/phases/5F_LC_LOG.md` and `docs/AGENT_REPORT.md`.)*
- `V1..V10` and `src/test/resources/contract/*` `git diff`: empty (0 modifications).

## 6. Things NOT Verified
- Live multi-repo execution with SentinelPay publishing `AlertBlocked` to local Docker Kafka (`localhost:9092`) was not run; verified via Testcontainers Kafka + PostgreSQL in `AlertBlockedFreezeIntegrationTest`.

## 7. Manual Steps for the User
1. Review changes on branch `phase-5f-freeze` (`git status`, `git diff`), then stage, commit, and push when ready.
2. When running locally via Docker Compose, restart LedgerCore so Flyway applies `V11__processed_decision_events.sql` and `KafkaConfig` creates `sentinelpay.decisions.v1` and `sentinelpay.decisions.v1.dlt`.

## 8. Known Limitations & Open Issues
- Local Docker Kafka runs `PLAINTEXT` without authentication or ACLs; any local process able to write to `localhost:9092` can publish `AlertBlocked` and freeze customer accounts. Production requires mTLS/SASL_SSL and topic ACLs.

---

## 9. Phase 5F-LC-FIX Addendum (2026-12-25)
- **Transient DB Error Handler (`src/main/java/com/ledgercore/outbox/KafkaConfig.java`):**
  - Replaced the fixed 3-retry handler with `DefaultErrorHandler.setBackOffFunction(...)` via `KafkaConfig.resolveFreezeBackOff(ex, transientRetryInitialMs)`:
    - **Non-retryable (`NonRetryableDecisionException`, `AccountNotFoundException`):** `FixedBackOff(0L, 0L)` + `addNotRetryableExceptions(...)` -> routes straight to `sentinelpay.decisions.v1.dlt`.
    - **Transient DB errors (`isTransientDatabaseException(ex)` traversing the full causal chain):** `TransientDataAccessException`, `DataAccessResourceFailureException`, `CannotCreateTransactionException`, `TransactionTimedOutException`, `JDBCConnectionException`, `LockTimeoutException`, `PessimisticLockException`, `SQLTransientException`, `ConnectException`, `SocketTimeoutException`, and `SQLException` with PostgreSQL SQLStates `08*`, `40001`, `40P01`, `55P03`, `57P01`, `57P02`, `57P03` -> `ExponentialBackOff(transientRetryInitialMs, 2.0)` with `maxInterval=30_000L`, `maxElapsedTime=Long.MAX_VALUE`, `maxAttempts=Long.MAX_VALUE` (infinite retries, never sent to DLT).
    - **Other unexpected errors:** `FixedBackOff(500L, 3L)` (3 retries, then DLT).
- **New Tests:**
  - `src/test/java/com/ledgercore/freeze/FreezeErrorHandlerTest.java` (3 unit tests): Verifies wrapped/direct transient DB exceptions, non-retryable decision errors, and unexpected errors.
  - `src/test/java/com/ledgercore/freeze/AlertBlockedTransientRetryIntegrationTest.java` (1 integration test): Simulates 5 consecutive transient DB failures (`CannotAcquireLockException` x3 + `CannotCreateTransactionException` x2) on `ProcessedDecisionEventRepository.insertIfAbsent`, verifies retry recovery on attempt 6, account ends `FROZEN`, 1 `ACCOUNT_FROZEN` audit row, and nothing in `sentinelpay.decisions.v1.dlt`.
- **Surefire JVM Exit Hang Root Cause & Fix (`src/test/java/com/ledgercore/TestcontainersConfiguration.java`):**
  - **Root cause:** On `System.exit(0)`, Testcontainers' `ResourceReaper` stopped the shared `KafkaContainer` concurrently with `SpringApplicationShutdownHook` closing multiple cached `ApplicationContext`s (`OutboxRelay` / `KafkaProducer` / `@KafkaListener`), causing `DefaultKafkaProducerFactory.destroy()` (`KafkaProducer.close()`) and listener shutdowns to block > 30s reconnecting to the stopped broker (`Connection to node -1 ... could not be established`), triggering Surefire's 30s fork kill.
  - **Fix:** Added `@Bean(destroyMethod = "")` on `postgresContainer()` and `kafkaContainer()` so Spring context shutdown does not prematurely close the shared static containers, and set bounded test shutdown/producer timeouts (`spring.kafka.producer.properties.request.timeout.ms=1000`, `spring.kafka.producer.properties.delivery.timeout.ms=2000`, `spring.lifecycle.timeout-per-shutdown-phase=2s`). Surefire now exits cleanly with zero 30s kill errors.
- **Full Test Suite Output (`$env:JAVA_TOOL_OPTIONS = ""; .\mvnw.cmd test`):**
  ```text
  [INFO] Results:
  [INFO]
  [INFO] Tests run: 217, Failures: 0, Errors: 0, Skipped: 0
  [INFO]
  [INFO] ------------------------------------------------------------------------
  [INFO] BUILD SUCCESS
  [INFO] ------------------------------------------------------------------------
  [INFO] Total time:  03:35 min
  [INFO] Finished at: 2026-12-25T23:19:33+05:30
  [INFO] ------------------------------------------------------------------------
  ```
