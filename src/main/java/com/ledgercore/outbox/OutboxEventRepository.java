package com.ledgercore.outbox;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Repository
public interface OutboxEventRepository extends JpaRepository<OutboxEvent, UUID> {

    @Query(value = "SELECT * FROM outbox_events WHERE published_at IS NULL AND quarantined_at IS NULL ORDER BY created_at, id LIMIT :batchSize FOR UPDATE SKIP LOCKED", nativeQuery = true)
    List<OutboxEvent> findOldestUnpublishedForUpdate(@Param("batchSize") int batchSize);

    @Modifying
    @Query("UPDATE OutboxEvent e SET e.publishedAt = :publishedAt WHERE e.id = :id")
    int markPublished(@Param("id") UUID id, @Param("publishedAt") Instant publishedAt);

    @Modifying
    @Query("UPDATE OutboxEvent e SET e.attempts = e.attempts + 1, e.lastError = :lastError WHERE e.id = :id")
    int recordAttemptFailure(@Param("id") UUID id, @Param("lastError") String lastError);

    @Modifying
    @Query("UPDATE OutboxEvent e SET e.attempts = e.attempts + 1, e.lastError = :lastError, e.quarantinedAt = :quarantinedAt WHERE e.id = :id")
    int quarantine(@Param("id") UUID id, @Param("lastError") String lastError, @Param("quarantinedAt") Instant quarantinedAt);

    @Modifying
    @Query(value = "DELETE FROM outbox_events WHERE id IN (SELECT id FROM outbox_events WHERE published_at IS NOT NULL AND published_at < :cutoff ORDER BY published_at, id LIMIT :batchSize)", nativeQuery = true)
    int purgeOldPublished(@Param("cutoff") Instant cutoff, @Param("batchSize") int batchSize);

    long countByPublishedAtIsNull();

    @Query("SELECT COUNT(e) FROM OutboxEvent e WHERE e.publishedAt IS NULL AND e.quarantinedAt IS NULL")
    long countUnpublished();

    @Query("SELECT COUNT(e) FROM OutboxEvent e WHERE e.quarantinedAt IS NOT NULL")
    long countQuarantined();

    @Query(value = "SELECT MIN(created_at) FROM outbox_events WHERE published_at IS NULL AND quarantined_at IS NULL", nativeQuery = true)
    Instant findOldestUnpublishedCreatedAt();

    Optional<OutboxEvent> findByAggregateId(UUID aggregateId);

    List<OutboxEvent> findAllByAggregateId(UUID aggregateId);
}
