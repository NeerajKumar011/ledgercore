# LedgerCore Event Contracts & Kafka Publishing Specification

This document defines the event schemas, messaging semantics, partition key strategy, idempotency guarantees, and schema evolution policy for LedgerCore's event-driven architecture.

---

## 1. Event Contracts

All domain events published by LedgerCore adhere to an immutable JSON envelope with standardized metadata and domain-specific attributes.

### 1.1 `TransferCompleted` (Version 1)

The `TransferCompleted` event is emitted whenever an account-to-account transfer or system-funded deposit completes successfully and commits to the ledger.

- **Topic:** `ledgercore.transfers.v1`
- **Event Type:** `TransferCompleted`
- **Schema Version:** `1`
- **Kafka Headers:**
  - `eventId`: UUIDv4 string (matches payload `eventId`)
  - `eventType`: `TransferCompleted`
  - `schemaVersion`: `1`

#### JSON Schema Specification

```json
{
  "eventId": "3fa85f64-5717-4562-b3fc-2c963f66afa6",
  "schemaVersion": 1,
  "eventType": "TransferCompleted",
  "occurredAt": "2026-11-28T02:30:00.123456Z",
  "transferId": "9b1deb4d-3b7d-4bad-9bdd-2b0d7b3dcb6d",
  "kind": "TRANSFER",
  "fromAccountId": "c4d1b822-7f9a-4c91-9e73-8d01d4a7b001",
  "toAccountId": "d8e2c933-8a0b-4d02-af84-9e12e5b8c002",
  "amountMinor": 10500,
  "currency": "USD"
}
```

#### Field Definitions

| Field | Type | Required | Description |
|---|---|---|---|
| `eventId` | UUID string | Yes | Unique identifier for this outbox event (generated via UUIDv4). Serves as primary consumer deduplication key. |
| `schemaVersion` | Integer | Yes | Envelope schema version (`1`). |
| `eventType` | String | Yes | Name of domain event (`TransferCompleted`). |
| `occurredAt` | ISO-8601 String | Yes | UTC timestamp with microsecond precision indicating when the transfer transaction committed. |
| `transferId` | UUID string | Yes | Unique business identifier of the completed transfer entity. |
| `kind` | String | Yes | Transfer classification: `TRANSFER` (user-to-user) or `DEPOSIT` (system funding). |
| `fromAccountId` | UUID string | Conditional | Source account ID. `null` for external/system funding deposits where source is the system clearing account. |
| `toAccountId` | UUID string | Yes | Destination account ID receiving the funds. |
| `amountMinor` | Long (integer) | Yes | Transfer amount expressed in minor currency units (e.g., cents: 10500 = $105.00). |
| `currency` | String (3 chars) | Yes | ISO 4217 three-letter currency code (e.g., `USD`, `EUR`). |

---

## 2. Partition Key Strategy & Ordering Guarantees

Kafka guarantees total ordering **only within a single partition**. To ensure downstream consumers observe an account's transactions in strict chronological order, partition keys are assigned as follows:

1. **User-to-User Transfers (`kind = "TRANSFER"`):**
   - **Partition Key:** `fromAccountId.toString()`
   - **Rationale:** The source account's balance is debited. Downstream services tracking account ledger balances or fraud prevention must see debits from that account strictly serialized.
2. **System Deposits (`kind = "DEPOSIT"`):**
   - **Partition Key:** `toAccountId.toString()`
   - **Rationale:** Because deposits originate from the internal system funding account (`fromAccountId = null`), partitioning by the recipient account ensures that all balance credits for that account land on the same partition in sequential order.
3. **Multi-Partition Parallelism:**
   - The topic `ledgercore.transfers.v1` is provisioned with 3 partitions. Partitioning by account ID distributes traffic across partitions via murmur2 hash while preserving per-account causal ordering.
4. **Relay Ordering Guarantee:**
   - The transactional outbox table indexes rows by `(created_at, id) WHERE published_at IS NULL`.
   - The `OutboxRelay` queries unpublished events ordered by `created_at ASC, id ASC`.
   - Under single-relay operation or single-thread processing, events are dispatched to the Kafka producer in exact commit order.

---

## 3. Delivery Guarantees & Consumer Deduplication

LedgerCore implements **at-least-once** delivery via the Transactional Outbox pattern.

### 3.1 At-Least-Once Delivery Scenarios

- If the relay publishes an event to Kafka, receives an acknowledgment, but crashes before updating `outbox_events.published_at` in PostgreSQL, the event will be re-polled and republished upon recovery.
- Network timeouts, Kafka leader rebalances, or producer retries can also result in duplicate messages on the topic.

### 3.2 Consumer Idempotency Requirements

Downstream consumers **MUST** implement idempotency:
1. **Deduplication Key:** Consumers must use `eventId` (present in both Kafka message headers and the JSON payload) as the deduplication key.
2. **Idempotent Processing:**
   - Store processed `eventId`s in a persistent datastore (e.g., `processed_events` table with unique constraint on `event_id`).
   - Alternatively, execute state mutations via conditional Compare-And-Swap (CAS) keyed on `(entity_id, version)` or `(entity_id, last_processed_event_id)`.
3. **Do Not Rely on `transferId` for Deduplication:** While `transferId` identifies the transfer entity, future lifecycle events for the same transfer (e.g., refunds or chargebacks) would share `transferId` but carry a distinct `eventId`.

---

## 5. Outbox Hardening & Operational Controls

### 5.1 Duplicate Event Prevention
- **Unique Partial Index (`V9__audit_v2_and_outbox_hardening.sql`)**:
  - `idx_outbox_events_transfer_completed_unique ON outbox_events(aggregate_id) WHERE event_type = 'TransferCompleted'`
  - Guarantees at the database level that exactly one `TransferCompleted` event can ever be recorded for any given transfer ID.
  - Concurrently, `outbox_events` has a table constraint `chk_outbox_events_attempts CHECK (attempts >= 0)`.

### 5.2 Poison Message Quarantine Mechanism
- **Failure Threshold (`max-attempts`)**: Configurable via `ledgercore.outbox.max-attempts` (default: 10).
- When a poison or unparseable event fails publication `max-attempts` times:
  1. `OutboxRelay` updates `quarantined_at = clock.instant()`.
  2. Logs an `ERROR` with the outbox event ID only (no payload or secret data).
  3. Skips the event in all subsequent polling passes (`SELECT ... WHERE published_at IS NULL AND quarantined_at IS NULL`).
  4. Healthy outbox events continue processing without head-of-line blocking.

### 5.3 Administrative Status Monitoring
- **Endpoint**: `GET /api/v1/admin/outbox/status` (Requires `ADMIN` role).
- **Response**:
  ```json
  {
    "total": 12450,
    "unpublished": 0,
    "quarantined": 0,
    "oldestUnpublishedCreatedAt": null
  }
  ```

### 5.4 Broker State Persistence
- In `docker-compose.yml`, the Kafka container mounts a dedicated named volume `kafka_data:/var/lib/kafka/data`.
- This ensures topic partitions, committed consumer group offsets, and message logs survive container stop and restart cycles without data loss.

---

## 6. Inbound Decision Events (`sentinelpay.decisions.v1`)

LedgerCore consumes `AlertBlocked` (`schemaVersion: 1`) events from `sentinelpay.decisions.v1` using consumer group `ledgercore-freeze` (`ledgercore.freeze.enabled`, default `true`):
- **Idempotency**: Inserts `eventId` into `processed_decision_events` (`V11__processed_decision_events.sql`) inside the same transaction as the account freeze (`ON CONFLICT (event_id) DO NOTHING`).
- **Freeze Rules**: Locks account with `findByIdForUpdate`; freezes only `kind=CUSTOMER` and `status=ACTIVE` accounts; `SYSTEM`, `FROZEN`, and `CLOSED` accounts are logged no-ops. Audits `ACCOUNT_FROZEN` in the same transaction (account lock first, audit lock last).
- **DLT & Retries**: Malformed JSON, unsupported `schemaVersion`/`eventType`, invalid UUIDs, or unknown accounts are routed immediately to `sentinelpay.decisions.v1.dlt`. Transient database errors retry with backoff (`FixedBackOff(500ms, 3)`) before DLT recovery; offsets commit only after the transaction succeeds.


LedgerCore strictly adheres to backward and forward compatibility rules for all published events:

1. **Additive Changes Only (Minor Updates):**
   - New fields may be added to payloads as optional/nullable fields.
   - Consumers must configure their JSON deserializers to ignore unknown properties (`FAIL_ON_UNKNOWN_PROPERTIES = false`).
2. **No Field Deletions or Renaming:**
   - Existing fields must NEVER be removed, renamed, or have their data types changed within a schema version.
3. **Breaking Changes (Major Version Bump):**
   - Any incompatible structural modification requires incrementing `schemaVersion` (e.g., to `2`) and publishing to a new topic (e.g., `ledgercore.transfers.v2`).
   - Producers must dual-publish to both `v1` and `v2` during deprecation migration windows until downstream consumers have migrated.
