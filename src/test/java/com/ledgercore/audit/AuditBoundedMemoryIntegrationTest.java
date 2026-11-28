package com.ledgercore.audit;

import com.ledgercore.TestcontainersConfiguration;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest
@Import(TestcontainersConfiguration.class)
@TestPropertySource(properties = {
        "ledgercore.transfer.lock-timeout=3s"
})
public class AuditBoundedMemoryIntegrationTest {

    @Autowired
    private AuditService auditService;

    @Autowired
    private AuditRepository auditRepository;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @PersistenceContext
    private EntityManager entityManager;

    @Test
    @DisplayName("Task 4 & 7: 20,000 synthetic events (mixed v1+v2) verified with bounded memory and valid chain in <30s")
    public void testTwentyThousandEventsBoundedMemory() {
        // Query starting seq and head prev_hash
        Long currentHeadSeq = jdbcTemplate.queryForObject("SELECT COALESCE(MAX(seq), 0) FROM audit_events", Long.class);
        List<String> hashes = jdbcTemplate.query(
                "SELECT row_hash FROM audit_events ORDER BY seq DESC LIMIT 1",
                (rs, rowNum) -> rs.getString("row_hash")
        );
        String prevHash = hashes.isEmpty() ? AuditCanonicalizer.GENESIS_PREV_HASH : hashes.get(0);

        int totalEvents = 20_000;
        int batchSize = 1_000;
        long startSeq = currentHeadSeq != null ? currentHeadSeq + 1 : 1L;
        Instant baseTime = Instant.now().truncatedTo(ChronoUnit.MICROS);

        long startGenerateMs = System.currentTimeMillis();

        String insertSql = """
            INSERT INTO audit_events (
                seq, id, occurred_at, actor_user_id, actor_role, action, outcome,
                target_type, target_id, request_id, client_ip, details, prev_hash, row_hash, hash_version
            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?::jsonb, ?, ?, ?)
        """;

        String runningPrevHash = prevHash;
        List<Object[]> batchArgs = new ArrayList<>(batchSize);

        for (int i = 0; i < totalEvents; i++) {
            long seq = startSeq + i;
            UUID eventId = UUID.randomUUID();
            Instant occurredAt = baseTime.plus(i, ChronoUnit.MILLIS);
            String action = (i % 2 == 0) ? "SYNTHETIC_A" : "SYNTHETIC_B";
            String targetId = "target-" + (i % 500);
            String details = "{\"idx\":" + i + "}";
            short hashVersion = (short) (i < 10_000 ? 1 : 2);

            String rowHash;
            if (hashVersion == 2) {
                rowHash = AuditCanonicalizer.computeRowHashV2(
                        seq, eventId, occurredAt, null, "SYSTEM", action, "SUCCESS",
                        "SYNTHETIC", targetId, "req-" + seq, "127.0.0.1", details, runningPrevHash
                );
            } else {
                rowHash = AuditCanonicalizer.computeRowHash(
                        seq, eventId, occurredAt, null, "SYSTEM", action, "SUCCESS",
                        "SYNTHETIC", targetId, "req-" + seq, "127.0.0.1", details, runningPrevHash
                );
            }

            batchArgs.add(new Object[]{
                    seq,
                    eventId,
                    Timestamp.from(occurredAt),
                    null,
                    "SYSTEM",
                    action,
                    "SUCCESS",
                    "SYNTHETIC",
                    targetId,
                    "req-" + seq,
                    "127.0.0.1",
                    details,
                    runningPrevHash,
                    rowHash,
                    hashVersion
            });

            runningPrevHash = rowHash;

            if (batchArgs.size() == batchSize) {
                jdbcTemplate.batchUpdate(insertSql, batchArgs);
                batchArgs.clear();
            }
        }
        if (!batchArgs.isEmpty()) {
            jdbcTemplate.batchUpdate(insertSql, batchArgs);
            batchArgs.clear();
        }

        long insertDurationMs = System.currentTimeMillis() - startGenerateMs;
        assertThat(insertDurationMs)
                .withFailMessage("Insertion of 20,000 synthetic events should take <30s, took %d ms", insertDurationMs)
                .isLessThan(30_000);

        // Verify chain execution
        long startVerifyMs = System.currentTimeMillis();
        AuditVerificationResponse response = auditService.verifyChain();
        long verifyDurationMs = System.currentTimeMillis() - startVerifyMs;

        assertThat(response.valid())
                .withFailMessage("Chain verification must be valid: first broken seq=%s", response.firstBrokenSeq())
                .isTrue();
        assertThat(response.eventsChecked()).isGreaterThanOrEqualTo(totalEvents);
        assertThat(verifyDurationMs)
                .withFailMessage("Verification must be fast and bounded (<30s), took %d ms", verifyDurationMs)
                .isLessThan(30_000);

        // Assert that the EntityManager does not hold all 20,000 entities in session (bounded memory)
        assertThat(auditService.getPeakSessionEntityCount())
                .withFailMessage("Peak session entity count must not grow unbounded (expected <= %d, got %d)", batchSize, auditService.getPeakSessionEntityCount())
                .isLessThanOrEqualTo(batchSize);
    }
}
