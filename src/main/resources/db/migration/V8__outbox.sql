-- Phase 5 Step A: Transactional Outbox Pattern
-- Table storing durable domain events written in the same transaction as transfers.
-- Immutability trigger enforces that UPDATE can only touch published_at, attempts, and last_error.
-- DELETE is permitted exclusively for rows where published_at is not null (archival/purge).

CREATE TABLE outbox_events (
    id              UUID PRIMARY KEY,
    aggregate_type  VARCHAR(32) NOT NULL,
    aggregate_id    UUID NOT NULL,
    event_type      VARCHAR(64) NOT NULL,
    schema_version  INT NOT NULL,
    partition_key   VARCHAR(64) NOT NULL,
    payload         JSONB NOT NULL,
    occurred_at     TIMESTAMPTZ NOT NULL,
    created_at      TIMESTAMPTZ NOT NULL,
    published_at    TIMESTAMPTZ NULL,
    attempts        INT NOT NULL DEFAULT 0,
    last_error      VARCHAR(200) NULL
);

-- Partial index for high-throughput polling of unpublished events
CREATE INDEX idx_outbox_events_unpublished ON outbox_events (created_at, id)
WHERE published_at IS NULL;

-- Index for aggregate lookup and reconciliation
CREATE INDEX idx_outbox_events_aggregate ON outbox_events (aggregate_id, event_type);

-- Trigger: enforce append-only immutability and purge safety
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

CREATE TRIGGER trg_outbox_events_guard
    BEFORE UPDATE OR DELETE ON outbox_events
    FOR EACH ROW
    EXECUTE FUNCTION outbox_events_guard_update_and_delete();
