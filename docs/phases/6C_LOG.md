# Phase 6C Log — Final Polish (OpenAPI, Prometheus Metrics & MIT License)

**Date:** 2026-12-27  
**Goal:** Add disabled-by-default OpenAPI docs, authenticated Actuator/Micrometer Prometheus metrics with domain counters, and an MIT LICENSE, verified by integration tests.

---

## 1. Files Created / Modified

- **Modified:** `pom.xml` — Added `io.micrometer:micrometer-registry-prometheus` (version from Spring Boot `4.1.2` BOM) and `org.springdoc:springdoc-openapi-starter-webmvc-ui:3.3.1` (Spring Boot 4.x compatible 3.x release).
- **Created:** `src/main/java/com/ledgercore/config/OpenApiConfig.java` — OpenAPI 3 metadata and `bearerAuth` JWT security scheme.
- **Modified:** `src/main/resources/application.properties` — Exposed `health,prometheus,metrics` on Actuator (`show-details=never`) and disabled OpenAPI/Swagger UI by default (`springdoc.api-docs.enabled=false`, `springdoc.swagger-ui.enabled=false`).
- **Modified:** `src/main/java/com/ledgercore/security/SecurityConfig.java` — Restricted `/actuator/**` (other than public `/actuator/health`) to `ROLE_ADMIN`.
- **Modified:** `src/main/java/com/ledgercore/api/error/GlobalExceptionHandler.java` — Added `NoResourceFoundException` -> `404 Not Found` RFC 9457 `ProblemDetail` handler so disabled/unknown routes return `404` instead of `500`.
- **Modified:** `src/main/java/com/ledgercore/transfer/TransferService.java` — Added `ledgercore.transfers.total` counter (`status=completed|failed`, `kind=TRANSFER|DEPOSIT`), preserving convenience constructors for unit tests.
- **Modified:** `src/main/java/com/ledgercore/freeze/AlertBlockedConsumer.java` — Added `ledgercore.decisions.consumed.total` (`event_type`, `outcome=frozen|noop|duplicate`) and `ledgercore.freezes.total` (`source=decision`) counters.
- **Modified:** `src/main/java/com/ledgercore/outbox/OutboxRelay.java` — Added `ledgercore.outbox.published.total` and `ledgercore.outbox.quarantined.total` counters, preserving convenience constructors for tests.
- **Created:** `LICENSE` — MIT License under `Neeraj Kumar`.
- **Created:** `src/test/java/com/ledgercore/observability/ObservabilityIntegrationTest.java` — Tests `/actuator/health` (200 public), `/actuator/prometheus` and `/actuator/metrics` (401 unauth, 403 `CUSTOMER`/`ANALYST`, 200 `ADMIN`), `/v3/api-docs` (404 when disabled), and `ledgercore_transfers_total` exposure.
- **Created:** `src/test/java/com/ledgercore/observability/OpenApiEnabledIntegrationTest.java` — Tests `/v3/api-docs` and `/swagger-ui/index.html` when `springdoc.api-docs.enabled=true` and `springdoc.swagger-ui.enabled=true`.
- **Modified:** `README.md` — Documented tested OpenAPI/Actuator/Prometheus features and linked `LICENSE`.
- **Created:** `docs/phases/6C_LOG.md` — This phase log.

---

## 2. Decisions & Notes

- **`DecisionOutboxRelay`:** Not present in this repository (LedgerCore uses `OutboxRelay` for `TransferCompleted` events, which already polls in bounded batches of 100 and stops on the first broker failure except when quarantining poison events after `max-attempts`).
- **Spring Boot 4.1.2 `@SpringBootTest` metrics:** `spring-boot-micrometer-metrics-test` disables metrics export by default in tests unless `@AutoConfigureMetrics` (`org.springframework.boot.micrometer.metrics.test.autoconfigure.AutoConfigureMetrics`) is applied.

---

## 3. Verification Output

Command run (`$env:JAVA_TOOL_OPTIONS = ""`, admin bootstrap disabled as in CI):
```powershell
.\mvnw.cmd test "-DADMIN_EMAIL=" "-DADMIN_PASSWORD="
```

Verbatim summary:
```text
[INFO] Tests run: 220, Failures: 0, Errors: 0, Skipped: 0
[INFO] 
[INFO] ------------------------------------------------------------------------
[INFO] BUILD SUCCESS
[INFO] ------------------------------------------------------------------------
[INFO] Total time:  03:55 min
[INFO] Finished at: 2026-12-27T11:11:51+05:30
[INFO] ------------------------------------------------------------------------
```

---

## 4. Manual Steps for the User

1. Review `git status` and `git diff` to confirm all changes are clean and `.env` is untouched.
2. Stage, commit, and push when ready.
