# Phase 5C-LC Log

## 1. Goal & Date
- **Date:** 2026-12-23
- **Goal:** Implement the LedgerCore side of the LedgerCore <-> SentinelPay integration: golden `TransferCompleted` v1 contract samples with SHA-256 checksums, contract tests against `TransferEventFactory`, a PowerShell 5.1 demo burst script (`scripts/demo-burst.ps1`), an end-to-end manual integration runbook (`docs/INTEGRATION.md`), `.env.example` `DB_PORT` note, and startup rejection of the dummy `AUDIT_HMAC_KEY` outside the `test` profile.

## 2. Files Created / Modified / Deleted
- `docs/samples/transfer-completed-transfer.json` (created): Golden JSON sample for a `TRANSFER` event (`TransferCompleted` v1) matching `TransferEventFactory` output.
- `docs/samples/transfer-completed-deposit.json` (created): Golden JSON sample for a `DEPOSIT` event (`TransferCompleted` v1, `fromAccountId: null`) matching `TransferEventFactory` output.
- `docs/samples/CHECKSUMS.txt` (created): SHA-256 checksums of both golden sample JSON files.
- `docs/samples/README.md` (created): Documents byte-for-byte copy rule into SentinelPay and `schemaVersion` governance.
- `src/main/java/com/ledgercore/outbox/TransferEventFactory.java` (modified): Added `createTransferCompletedEvent(UUID eventId, ...)` overload so contract tests can pass a fixed `eventId` and fixed `Instant` without altering existing callers.
- `src/test/java/com/ledgercore/outbox/TransferEventContractTest.java` (created): Verifies `TransferEventFactory` output (field names, types, null handling, microsecond timestamp, and Kafka partition key rule) against both golden sample files.
- `scripts/demo-burst.ps1` (created): PowerShell 5.1 script reading `ADMIN_EMAIL`/`ADMIN_PASSWORD` from environment variables to run normal, 6x burst (`VELOCITY`), and >1,000,000 minor-unit (`HIGH_VALUE`) transfers with unique `Idempotency-Key` headers.
- `docs/INTEGRATION.md` (created): Manual end-to-end run order (LedgerCore compose + app -> SentinelPay mongo + app -> `demo-burst.ps1` -> `sentinelpay.alerts.v1` and Mongo `alerts`) and Windows PowerShell pitfalls.
- `.env.example` (modified): Added `DB_PORT` comment noting `5432` default and `5433` fallback when `5432` is busy.
- `src/main/java/com/ledgercore/audit/AuditService.java` (modified): Added check rejecting `DUMMY_AUDIT_HMAC_KEY` outside the `test` profile (`!environment.acceptsProfiles(Profiles.of("test"))`).
- `src/test/java/com/ledgercore/audit/AuditHmacKeyStartupFailureTest.java` (created): Unit tests verifying `AuditService` rejects missing, short, and dummy `AUDIT_HMAC_KEY` outside the `test` profile without leaking key material.
- `docs/phases/5C-LC_LOG.md` (created): This phase log.
- `docs/AGENT_REPORT.md` (modified): Updated current status and appended Phase 5C-LC entry.

## 3. Decisions & Deviations
- Added a `createTransferCompletedEvent(UUID eventId, ...)` overload in `TransferEventFactory` (delegated to by the existing 7-arg method) rather than using reflection or mocking `UUID.randomUUID()`, keeping production behavior unchanged while allowing deterministic contract tests.
- Added a package/public `AuditService(..., boolean isTestProfile)` constructor overload delegated to by the `@Autowired` constructor (using `org.springframework.core.env.Environment`) and the 3-arg unit-test constructor, avoiding any compile-scope dependency on `spring-test` (`MockEnvironment`).
- No tasks were skipped.

## 4. Exact Commands & Real Output
1. Contract & startup key unit tests:
   Command: `$env:JAVA_TOOL_OPTIONS = ""; cd a:\Projects\ledgercore; .\mvnw.cmd test -Dtest="TransferEventContractTest,AuditHmacKeyStartupFailureTest"`
   ```text
   [INFO] Results:
   [INFO]
   [INFO] Tests run: 5, Failures: 0, Errors: 0, Skipped: 0
   [INFO]
   [INFO] ------------------------------------------------------------------------
   [INFO] BUILD SUCCESS
   [INFO] ------------------------------------------------------------------------
   [INFO] Total time:  21.614 s
   [INFO] Finished at: 2026-12-23T10:35:01+05:30
   [INFO] ------------------------------------------------------------------------
   ```
2. Full test suite:
   Command: `$env:JAVA_TOOL_OPTIONS = ""; cd a:\Projects\ledgercore; .\mvnw.cmd test`
   ```text
   [INFO] Results:
   [INFO]
   [INFO] Tests run: 202, Failures: 0, Errors: 0, Skipped: 0
   [INFO]
   [INFO] ------------------------------------------------------------------------
   [INFO] BUILD SUCCESS
   [INFO] ------------------------------------------------------------------------
   [INFO] Total time:  03:15 min
   [INFO] Finished at: 2026-12-23T10:38:27+05:30
   [INFO] ------------------------------------------------------------------------
   ```

## 5. Read-Only Git Output
- `git branch --show-current`:
  ```text
  phase-5c-contract
  ```
- `git status --short`:
  ```text
   M .env.example
   M src/main/java/com/ledgercore/audit/AuditService.java
   M src/main/java/com/ledgercore/outbox/TransferEventFactory.java
  ?? docs/INTEGRATION.md
  ?? docs/samples/
  ?? scripts/
  ?? src/test/java/com/ledgercore/audit/AuditHmacKeyStartupFailureTest.java
  ?? src/test/java/com/ledgercore/outbox/TransferEventContractTest.java
  ```
  *(Plus `docs/phases/5C-LC_LOG.md` and `docs/AGENT_REPORT.md` created/updated at end of phase.)*
- `git diff --stat`:
  ```text
   .env.example                                       |  1 +
   .../java/com/ledgercore/audit/AuditService.java    | 22 +++++++++++++++++++---
   .../ledgercore/outbox/TransferEventFactory.java    | 22 +++++++++++++++++++++-
   3 files changed, 41 insertions(+), 4 deletions(-)
  ```
- `git log --oneline -8`:
  ```text
  85807ab Merge pull request #3 from NeerajKumar011/phase-5a-fix
  5a9a7ce fix(audit,outbox): deadlock elimination, fail-open auth, audit v2 canonicalization & outbox quarantine (Phase 5A-Fix)
  a88c9b3 Merge pull request #2 from NeerajKumar011/phase-4c-audit
  9eb201d fix(security): 4D review fixes; feat(outbox): transactional outbox and Kafka relay (5A)
  f389105 feat(audit): tamper-evident audit log, token cleanup, chunked 413 handling (4C)
  34dd034 Merge pull request #1 from NeerajKumar011/phase-3a-rest-api
  d4a63ab fix(security): remediate 4A review findings; feat(security): refresh tokens, revocation, lockout, rate limiting (4B)
  1c8acbc feat: REST API (3A) and JWT authentication/authorization (4A)
  ```

## 6. Things NOT Verified
- Live end-to-end execution across LedgerCore (`docker compose up -d` + `spring-boot:run`), SentinelPay (`mongo` + `scripts/run-local.ps1 -Mode shared`), `scripts/demo-burst.ps1`, `sentinelpay.alerts.v1` Kafka topic, and MongoDB `alerts` collection was not run (requires both repositories running manually and the user's `.env` / `ADMIN_EMAIL` / `ADMIN_PASSWORD`).
- Real startup of `LedgercoreApplication` via `spring-boot:run` with `AUDIT_HMAC_KEY` set to the dummy value outside `test` profile was not run directly; the check is verified via unit tests on `AuditService` (`AuditHmacKeyStartupFailureTest`).

## 7. Manual Steps for the User
1. **Start LedgerCore infrastructure (Window 1):** `docker compose up -d` then `docker compose ps` -> see `ledgercore-db` and `ledgercore-kafka` as `(healthy)`.
2. **Start LedgerCore app (Window 2):** `$env:JAVA_TOOL_OPTIONS = ""; .\mvnw.cmd spring-boot:run` -> see `Started LedgercoreApplication` listening on `127.0.0.1:8081`.
3. **Start SentinelPay MongoDB & app (Windows 3 & 4):** Start SentinelPay MongoDB, then run `.\scripts\run-local.ps1 -Mode shared` -> see SentinelPay connected to `localhost:9092` and MongoDB.
4. **Run demo script (Window 5):** Set `$env:ADMIN_EMAIL` and `$env:ADMIN_PASSWORD` in that shell and run `.\scripts\demo-burst.ps1` -> see HTTP `200`/`201` for admin login, 2 registrations/logins, 2 accounts, 1 deposit, 1 normal transfer, 6 burst transfers, and 1 high-value transfer.
5. **Verify alerts (Window 6):** Watch `sentinelpay.alerts.v1` via `docker exec -it ledgercore-kafka /opt/kafka/bin/kafka-console-consumer.sh --bootstrap-server localhost:9092 --topic sentinelpay.alerts.v1 --from-beginning` and check SentinelPay Mongo `alerts` collection -> see `VELOCITY` and `HIGH_VALUE` alerts.

## 8. Known Limitations & Open Issues
- Running `scripts/demo-burst.ps1` more than twice within 60 seconds from the same IP will hit `RateLimitingFilter`'s `POST /api/v1/auth/register` limit (5/min) and return HTTP `429`.
- End-to-end LedgerCore <-> SentinelPay alert generation remains unverified until the manual run in `docs/INTEGRATION.md` is completed.
