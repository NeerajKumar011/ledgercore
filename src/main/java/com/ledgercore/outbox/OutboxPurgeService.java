package com.ledgercore.outbox;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;

/**
 * Scheduled purge service for published outbox events older than retention period.
 * Processes purges in bounded batches of 1000 rows. Callable directly from tests.
 */
@Service
public class OutboxPurgeService {

    private static final Logger log = LoggerFactory.getLogger(OutboxPurgeService.class);
    private static final int BATCH_SIZE = 1000;

    private final OutboxEventRepository outboxEventRepository;
    private final TransactionTemplate transactionTemplate;
    private final Clock clock;
    private final Duration retention;

    public OutboxPurgeService(OutboxEventRepository outboxEventRepository,
                              TransactionTemplate transactionTemplate,
                              Clock clock,
                              @Value("${ledgercore.outbox.retention:14d}") Duration retention) {
        this.outboxEventRepository = outboxEventRepository;
        this.transactionTemplate = transactionTemplate;
        this.clock = clock;
        this.retention = retention;
    }

    @Scheduled(cron = "${ledgercore.outbox.purge-cron:0 0 * * * *}")
    public int purgeOldPublishedEvents() {
        return purgeOldPublishedEvents(retention);
    }

    public int purgeOldPublishedEvents(Duration customRetention) {
        Duration effectiveRetention = customRetention != null ? customRetention : retention;
        Instant cutoff = clock.instant().minus(effectiveRetention);
        int totalDeleted = 0;

        while (true) {
            Integer deleted = transactionTemplate.execute(status ->
                    outboxEventRepository.purgeOldPublished(cutoff, BATCH_SIZE)
            );
            if (deleted == null || deleted == 0) {
                break;
            }
            totalDeleted += deleted;
            if (deleted < BATCH_SIZE) {
                break;
            }
        }

        if (totalDeleted > 0) {
            log.info("Purged {} published outbox events older than {}", totalDeleted, cutoff);
        }
        return totalDeleted;
    }
}
