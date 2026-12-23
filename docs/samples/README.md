# TransferCompleted v1 Golden Contract Samples

These JSON files are the canonical contract fixtures for the `TransferCompleted` (`schemaVersion: 1`) event emitted by `TransferEventFactory` to Kafka topic `ledgercore.transfers.v1`:

- `transfer-completed-transfer.json`: Customer-to-customer transfer (`kind = "TRANSFER"`, Kafka key = `fromAccountId`).
- `transfer-completed-deposit.json`: System-funded deposit (`kind = "DEPOSIT"`, `fromAccountId = null`, Kafka key = `toAccountId`).

## Integration Contract Rules

1. **Byte-for-Byte Copy**: These files are copied byte-for-byte into the **SentinelPay** repository. Verify integrity after copying using the SHA-256 hashes in `CHECKSUMS.txt`.
2. **Schema Versioning**: Any change to field names, types, nullability, or semantics requires an explicit `schemaVersion` decision (incrementing `schemaVersion` and/or introducing a new topic version per `docs/EVENTS.md`). Never silently mutate these samples.
3. **Contract Test**: `TransferEventContractTest` validates `TransferEventFactory` output against these files on every build.
