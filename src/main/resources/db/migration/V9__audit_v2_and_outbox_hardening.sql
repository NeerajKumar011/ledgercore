-- Phase 5A-Fix: Audit v2 Canonicalization and Transactional Outbox Hardening
-- Never modify V1-V8; all additions are additive in V9.

-- 1. Audit Log Hardening: Hash Versioning (v1 = legacy delimiter, v2 = length-prefixed)
ALTER TABLE audit_events ADD COLUMN hash_version SMALLINT NOT NULL DEFAULT 1;

-- 2. Transactional Outbox Hardening: Unique Partial Index for TransferCompleted
CREATE UNIQUE INDEX idx_outbox_events_transfer_completed_unique
ON outbox_events (aggregate_id)
WHERE event_type = 'TransferCompleted';

-- 3. Attempts Check Constraint
ALTER TABLE outbox_events ADD CONSTRAINT chk_outbox_events_attempts CHECK (attempts >= 0);

-- 4. Quarantined At Column
ALTER TABLE outbox_events ADD COLUMN quarantined_at TIMESTAMPTZ NULL;

-- 5. Update Outbox Guard Trigger Function to permit updates to quarantined_at
CREATE OR REPLACE FUNCTION outbox_events_guard_update_and_delete()
RETURNS TRIGGER AS $$
BEGIN
    IF TG_OP = 'UPDATE' THEN
        IF NEW.id <> OLD.id OR
           NEW.aggregate_type <> OLD.aggregate_type OR
           NEW.aggregate_id <> OLD.aggregate_id OR
           NEW.event_type <> OLD.event_type OR
           NEW.schema_version <> OLD.schema_version OR
           NEW.partition_key <> OLD.partition_key OR
           NEW.payload <> OLD.payload OR
           NEW.occurred_at <> OLD.occurred_at OR
           NEW.created_at <> OLD.created_at THEN
            RAISE EXCEPTION 'outbox_events is append-only: immutable columns cannot be modified'
                USING ERRCODE = '55000';
        END IF;
        RETURN NEW;
    ELSIF TG_OP = 'DELETE' THEN
        IF OLD.published_at IS NULL THEN
            RAISE EXCEPTION 'outbox_events DELETE forbidden: unpublished events cannot be deleted'
                USING ERRCODE = '55000';
        END IF;
        RETURN OLD;
    END IF;
    RETURN NULL;
END;
$$ LANGUAGE plpgsql;

-- 6. Before Truncate Guard on outbox_events
CREATE OR REPLACE FUNCTION outbox_events_guard_truncate()
RETURNS TRIGGER AS $$
BEGIN
    RAISE EXCEPTION 'TRUNCATE forbidden on outbox_events'
        USING ERRCODE = '55000';
    RETURN NULL;
END;
$$ LANGUAGE plpgsql;

CREATE TRIGGER trg_outbox_events_truncate
    BEFORE TRUNCATE ON outbox_events
    FOR EACH STATEMENT
    EXECUTE FUNCTION outbox_events_guard_truncate();

-- 7. High-throughput polling index excluding quarantined rows
CREATE INDEX idx_outbox_events_unquarantined_unpublished
ON outbox_events (created_at, id)
WHERE published_at IS NULL AND quarantined_at IS NULL;
