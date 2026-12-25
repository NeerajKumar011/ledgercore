-- V11__processed_decision_events.sql
-- Phase 5F-LC: Idempotency table for consumed SentinelPay decision events

CREATE TABLE processed_decision_events (
    event_id     UUID PRIMARY KEY,
    alert_id     UUID NOT NULL,
    account_id   UUID NOT NULL,
    event_type   VARCHAR(64) NOT NULL,
    processed_at TIMESTAMPTZ NOT NULL DEFAULT now()
);
