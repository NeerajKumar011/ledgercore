# Phase 6B Log — Portfolio README

**Date:** 2026-12-27  
**Goal:** Rewrite `README.md` as a clear, accurate, recruiter-ready portfolio overview of LedgerCore and its integration with SentinelPay, with zero code or CI workflow changes.

---

## 1. Files Created / Modified / Deleted

- **Modified:** `README.md` — Rewritten with project overview, LedgerCore ↔ SentinelPay connection, Mermaid sequence diagram, tech stack, key design decisions, exact Windows run steps, test instructions, `docs/images/` Screenshots section & checklist, known limitations, and links to both repositories.
- **Created:** `docs/phases/6B_LOG.md` — This phase log.
- **Modified:** `docs/AGENT_REPORT.md` — Updated `Current status` and appended Entry 28.

No Java source files, Flyway migrations, scripts, or `.github/workflows/ci.yml` were modified.

---

## 2. Claims Checked Against Repository Sources

| Claim in `README.md` | Verified Source |
| --- | --- |
| CI badge URL `NeerajKumar011/ledgercore/actions/workflows/ci.yml` | `README.md` (existing badge) & `.github/workflows/ci.yml` |
| Java `25`, Spring Boot `4.1.2`, Testcontainers `2.0.5`, Surefire `3.5.6` | `pom.xml` |
| PostgreSQL `18`, `apache/kafka:3.8.0` KRaft, loopback `127.0.0.1` bindings | `docker-compose.yml` |
| `server.port=8081`, `server.address=127.0.0.1`, `ledgercore.jwt.expiration=15m` | `src/main/resources/application.properties` |
| Flyway migrations `V1` through `V11` | `src/main/resources/db/migration/` |
| Key generation via `java scripts/GenerateJwtKeys.java` (`keys/jwt-private.pem`, `keys/jwt-public.pem`) | `scripts/GenerateJwtKeys.java` / `.env.example` |
| Burst demo via `.\scripts\demo-burst.ps1` and SentinelPay `scripts/run-local.ps1 -Mode shared` | `docs/INTEGRATION.md`, `scripts/demo-burst.ps1` |
| Kafka topics `ledgercore.transfers.v1` and `sentinelpay.decisions.v1` (`ledgercore-freeze`, `sentinelpay.decisions.v1.dlt`) | `OutboxRelay` / `AlertBlockedConsumer` / `docs/EVENTS.md` |
| Quarantine after 10 failures, `FOR UPDATE SKIP LOCKED`, `acks=all`, idempotent producer | `OutboxRelay` / `application.properties` |
| Audit hash chain (`pg_advisory_xact_lock`, v2 length-prefixed, `AUDIT_HMAC_KEY`, `/api/v1/admin/audit/verify`, `/head`) | `AuditService` / `V7__audit_log.sql` / `V9__audit_v2_and_outbox_hardening.sql` |
| Test command `$env:JAVA_TOOL_OPTIONS = ""; .\mvnw.cmd test` | `docs/AGENT_REPORT.md` / `pom.xml` |
| Forbidden claims omitted (no real-time push, no cross-service exactly-once, no transfer reversal, no geo-velocity on real data, no production-readiness, no "microservices" label for LedgerCore alone, no claim that remote CI passes or live freeze flow was verified) | Checked directly against `README.md` |

---

## 3. Unverified Items

- **Remote GitHub Actions CI run:** Not verified from this local session (requires pushing to GitHub).
- **Live cross-repository freeze flow & screenshots:** Not executed in this docs-only phase; requires running LedgerCore + SentinelPay together manually.

---

## 4. Manual Steps for the User

1. Capture the 5 screenshots listed in `README.md` and save them under `docs/images/`:
   - `docs/images/ledgercore-startup-health.png`
   - `docs/images/ledgercore-transfer-outbox.png`
   - `docs/images/sentinelpay-alerts-dashboard.png`
   - `docs/images/sentinelpay-block-freeze.png`
   - `docs/images/ledgercore-audit-verify.png`
2. Review `git status` and `git diff` to confirm only intended docs (and screenshots once taken) are staged.
3. Commit and push to GitHub when ready.
