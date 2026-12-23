# LedgerCore <-> SentinelPay Integration Runbook

> [!IMPORTANT]
> **MANUAL END-TO-END PROCEDURE**: This document describes a **manual** multi-repository run across LedgerCore and SentinelPay. It is **not** an automated cross-repo test. Any claim that LedgerCore <-> SentinelPay "works end to end" is only valid after you have personally executed these steps and observed the outputs below.

---

## 1. Prerequisites & Contract Samples

- **Golden Contract Samples**: `docs/samples/transfer-completed-transfer.json` and `docs/samples/transfer-completed-deposit.json` define the `TransferCompleted` (`schemaVersion: 1`) JSON schema published to Kafka topic `ledgercore.transfers.v1`.
- **SHA-256 Checksums**: `docs/samples/CHECKSUMS.txt`.
- **JWT Keys & JWKS (Phase 5D-LC)**: Before starting LedgerCore, generate local RS256 keys once with `java scripts/GenerateJwtKeys.java` (writes `keys/jwt-private.pem` and `keys/jwt-public.pem`; configure `JWT_PRIVATE_KEY_PATH` and `JWT_PUBLIC_KEY_PATH` in `.env`). LedgerCore exposes the public key at `GET http://127.0.0.1:8081/.well-known/jwks.json` and issues RS256 tokens with `iss=ledgercore` and `aud=["ledgercore","sentinelpay"]`.
- **Rate-Limit Behavior for Demo**: `RateLimitingFilter` allows 5 `POST /api/v1/auth/register` and 10 `POST /api/v1/auth/login` requests per minute per IP. `scripts/demo-burst.ps1` performs 2 registrations and 3 logins per run, which stays under the default limits (do not run it more than twice inside 60 seconds).

---

## 2. Manual End-to-End Run Order

Use **separate PowerShell windows** for each long-running process (see **Windows PowerShell Pitfalls** below).

### Step 1: Start LedgerCore Infrastructure (`db` + `kafka`) — *Window 1 (Docker)*
From `a:\Projects\ledgercore`:
```powershell
docker compose up -d
docker compose ps
```
**Expected output:** Both `ledgercore-db` (`postgres:18`) and `ledgercore-kafka` (`apache/kafka:3.8.0`) show `Up ... (healthy)` bound to `127.0.0.1` (`5432` or your `DB_PORT`, and `9092`).

### Step 2: Start LedgerCore Application on Port `8081` — *Window 2 (LedgerCore App)*
From `a:\Projects\ledgercore`:
```powershell
$env:JAVA_TOOL_OPTIONS = ""
.\mvnw.cmd spring-boot:run
```
**Expected output:** Log line `Started LedgercoreApplication in ... seconds` listening on `127.0.0.1:8081`, and `OutboxRelay` polling `ledgercore.transfers.v1`.

### Step 3: Start SentinelPay MongoDB — *Window 3 (SentinelPay Infra)*
From the SentinelPay repository, start its MongoDB container/service per the SentinelPay runbook and confirm MongoDB is healthy.

### Step 4: Start SentinelPay Application in Shared Mode — *Window 4 (SentinelPay App)*
From the SentinelPay repository:
```powershell
.\scripts\run-local.ps1 -Mode shared
```
**Expected output:** SentinelPay connects to LedgerCore's Kafka broker on `localhost:9092`, subscribes to `ledgercore.transfers.v1`, and connects to SentinelPay's MongoDB.

### Step 5: Run the Demo Burst Script — *Window 5 (Demo Client)*
From `a:\Projects\ledgercore`, set your admin credentials in the environment (matching your `.env` values) and run:
```powershell
$env:ADMIN_EMAIL = "admin@example.com"
$env:ADMIN_PASSWORD = "<your-admin-password>"
.\scripts\demo-burst.ps1
```
**Expected output:**
- Admin login: `200`
- Register sender & receiver: `201`, `201`
- Login sender & receiver: `200`, `200`
- Create sender & receiver accounts: `201`, `201`
- Fund sender (`5,000,000` USD minor): `201`
- Normal transfer (`1,500`): `201`
- Burst transfers `1/6` .. `6/6` (`2,500` each): `201` each
- High-value transfer (`1,500,000`): `201`

### Step 6: Watch `sentinelpay.alerts.v1` and MongoDB `alerts` — *Window 6 (Verification)*
1. **Watch the Kafka alert topic inside `ledgercore-kafka`:**
   ```powershell
   docker exec -it ledgercore-kafka /opt/kafka/bin/kafka-console-consumer.sh --bootstrap-server localhost:9092 --topic sentinelpay.alerts.v1 --from-beginning
   ```
   **Expected output:** JSON alert records emitted by SentinelPay for `VELOCITY` (more than 4 transfers from the sender within 60 seconds) and `HIGH_VALUE` (transfer above `1,000,000` minor units).
2. **Inspect the MongoDB `alerts` collection** (from SentinelPay's MongoDB shell/container):
   ```javascript
   db.alerts.find().sort({ createdAt: -1 }).limit(10).pretty()
   ```
   **Expected output:** Matching `VELOCITY` and `HIGH_VALUE` alert documents persisted in MongoDB.

---

## 3. Windows PowerShell Pitfalls

1. **Separate PowerShell window for `docker compose`**: Always run `docker compose` in a **different** PowerShell window from `scripts/run-local.ps1` or any script that loads `.env` into process environment variables. In Docker Compose, shell environment variables override `.env`; a stale variable in your shell will cause a container to start with the wrong password or port.
2. **One window per long-running process**: Keep dedicated windows for (1) Docker commands, (2) LedgerCore app, (3) SentinelPay app, and (4) demo/consumer commands.
3. **Fresh window after editing `.env`**: If you edit `.env`, close the running app window and open a **fresh** PowerShell window before restarting so no old process environment variables persist.
4. **Volume deletion scope**: `docker compose down -v` deletes **only** that project's local Docker volumes (for LedgerCore: `ledgercore_pgdata` and `ledgercore_kafka_data`). It does not affect other Docker Compose projects.
