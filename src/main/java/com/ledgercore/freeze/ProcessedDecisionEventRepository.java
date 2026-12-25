package com.ledgercore.freeze;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import java.time.Instant;
import java.util.UUID;

@Repository
public class ProcessedDecisionEventRepository {

    private final JdbcClient jdbcClient;

    public ProcessedDecisionEventRepository(JdbcClient jdbcClient) {
        this.jdbcClient = jdbcClient;
    }

    /**
     * Atomically records a processed decision event ID.
     *
     * @return true if inserted (first time seeing eventId), false if already processed.
     */
    public boolean insertIfAbsent(UUID eventId, UUID alertId, UUID accountId, String eventType, Instant processedAt) {
        int rows = jdbcClient.sql("""
                INSERT INTO processed_decision_events (event_id, alert_id, account_id, event_type, processed_at)
                VALUES (:eventId, :alertId, :accountId, :eventType, :processedAt)
                ON CONFLICT (event_id) DO NOTHING
                """)
                .param("eventId", eventId)
                .param("alertId", alertId)
                .param("accountId", accountId)
                .param("eventType", eventType)
                .param("processedAt", java.sql.Timestamp.from(processedAt))
                .update();
        return rows == 1;
    }
}
