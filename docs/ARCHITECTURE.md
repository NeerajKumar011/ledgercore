# LedgerCore System Architecture

This document describes the high-level system architecture, database transactional boundaries, and event publishing pipeline for LedgerCore.

---

## 1. High-Level Architecture Overview

LedgerCore is a double-entry financial ledger and transaction processing system designed for zero data loss, strict concurrency safety, and guaranteed event publishing.

```
                           +------------------------+
                           |  Client / REST API     |
                           +-----------+------------+
                                       |
                                       v
                           +------------------------+
                           |  Spring Boot Service   |
                           |  (TransferService)     |
                           +-----------+------------+
                                       | (Atomic ACID Tx)
                                       v
               +-------------------------------------------------+
               |             PostgreSQL 18 Database              |
               |                                                 |
               |   +---------------+     +-------------------+   |
               |   |   transfers   |     |  ledger_entries   |   |
               |   +---------------+     +-------------------+   |
               |                     \ /                         |
               |                      x                          |
               |                     / \                         |
               |   +---------------+     +-------------------+   |
               |   |   accounts    |     |   outbox_events   |   |
               |   +---------------+     +-------------------+   |
               +-------------------------------------------------+
                                       ^
                                       | (Poller: SKIP LOCKED)
                           +-----------+------------+
                           |      OutboxRelay       |
                           +-----------+------------+
                                       |
                                       v (Kafka Send + ACK)
                           +------------------------+
                           |      Apache Kafka      |
                           |  ledgercore.transfers  |
                           +------------------------+
```

---

## 2. Transactional Outbox Pattern & Relay Architecture

### 2.1 The Distributed State Problem
In financial systems, performing a database write and publishing a message to a broker within the same business action suffers from dual-write failure:
- If the broker publish fails after the DB commits, events are lost.
- If the DB rolls back after publishing, ghost events are emitted.

### 2.2 Solution: Transactional Outbox
To guarantee that every `COMPLETED` transfer produces an event without distributed 2PC transactions:
1. When a transfer executes, `TransferService` writes the `transfers` record, two balanced `ledger_entries` records, updates account balances, and writes an `outbox_events` record **within the exact same database transaction**.
2. If the transaction rolls back for any reason, no outbox row is persisted.
3. An asynchronous poller (`OutboxRelay`) reads unpublished events using PostgreSQL's `SELECT ... FOR UPDATE SKIP LOCKED`, dispatches them to Kafka, and marks them published upon receiving broker acknowledgment.

### 2.3 End-to-End Sequence Diagram

```mermaid
sequenceDiagram
    autonumber
    actor Client
    participant Controller as TransferController
    participant Service as TransferService
    participant DB as PostgreSQL 18
    participant Relay as OutboxRelay (@Scheduled)
    participant Kafka as Apache Kafka 3.8

    Client->>Controller: POST /api/v1/transfers (Idempotency-Key)
    Controller->>Service: transfer(command)
    activate Service

    rect rgb(240, 248, 255)
        Note over Service,DB: Atomic Database Transaction
        Service->>DB: Check idempotency & acquire row locks (Pessimistic)
        Service->>DB: Validate balance, insert Transfer (COMPLETED)
        Service->>DB: Insert Ledger Entries (Debit & Credit balanced)
        Service->>DB: Update Account Balances
        Service->>DB: Insert OutboxEvent (published_at = NULL)
        Service->>DB: COMMIT Transaction
    end
    deactivate Service

    Controller-->>Client: 201 Created (TransferResponse)

    loop Outbox Polling (~500ms)
        activate Relay
        Relay->>DB: BEGIN TX
        Relay->>DB: SELECT * FROM outbox_events WHERE published_at IS NULL<br/>ORDER BY created_at ASC, id ASC LIMIT 100 FOR UPDATE SKIP LOCKED
        DB-->>Relay: List<OutboxEvent> (locked batch)

        loop For each event in batch
            Relay->>Kafka: send(topic="ledgercore.transfers.v1", key, payload, headers)
            Kafka-->>Relay: RecordMetadata ACK (topic, partition, offset)
            Relay->>DB: UPDATE outbox_events SET published_at = now() WHERE id = eventId
        end

        Relay->>DB: COMMIT TX (Releases row locks)
        deactivate Relay
    end

    Note over Relay,Kafka: Failure Handling:
    Note over Relay,Kafka: If Kafka is down, send throws Exception.<br/>Relay increments attempts, records last_error, rolls back remaining batch,<br/>and transfers continue processing uninterrupted.
```

---

## 3. Concurrency & Scaling Considerations

1. **`SKIP LOCKED` Concurrency:**
   - Multiple instances of `OutboxRelay` can run concurrently across clustered application nodes without contention or deadlocks. Each worker acquires a mutually exclusive batch of unpublished rows.
2. **Append-Only Database Guard:**
   - PostgreSQL trigger `trg_outbox_events_guard` enforces that core event fields (`event_id`, `event_type`, `payload`, `created_at`) cannot be modified once written. Only delivery metadata (`published_at`, `attempts`, `last_error`) can be updated.
3. **Partition-Preserving Relay:**
   - Under single relay polling or per-partition processing, chronological event ordering is maintained per account.
