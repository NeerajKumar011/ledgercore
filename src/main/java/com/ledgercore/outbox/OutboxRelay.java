package com.ledgercore.outbox;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * Transactional Outbox Relay: polls unpublished outbox events and publishes them to Kafka.
 *
 * <p><b>Guarantees:</b>
 * <ul>
 *   <li>At-least-once delivery to Kafka topic {@code ledgercore.transfers.v1}.</li>
 *   <li>Per-partition-key ordering is guaranteed only while a single relay instance publishes.
 *       Concurrent relays could interleave per-key sequence if one worker encounters transient lag or retries.</li>
 *   <li>Bounded 5-second broker acknowledgement timeout prevents connection stalling.</li>
 *   <li>Relay failures never block or slow down live transfer processing.</li>
 * </ul>
 */
@Component
public class OutboxRelay {

    private static final Logger log = LoggerFactory.getLogger(OutboxRelay.class);
    private static final int BATCH_SIZE = 100;
    private static final long ACK_TIMEOUT_SECONDS = 5;

    private final OutboxEventRepository outboxEventRepository;
    private final KafkaTemplate<String, String> kafkaTemplate;
    private final TransactionTemplate transactionTemplate;
    private final Clock clock;
    private final boolean enabled;
    private final int maxAttempts;
    private final MeterRegistry meterRegistry;

    // Test hook to inject failure immediately after Kafka send before published_at is recorded
    private volatile Runnable postKafkaSendHook;

    @org.springframework.beans.factory.annotation.Autowired
    public OutboxRelay(OutboxEventRepository outboxEventRepository,
                       KafkaTemplate<String, String> kafkaTemplate,
                       TransactionTemplate transactionTemplate,
                       Clock clock,
                       @Value("${ledgercore.outbox.enabled:true}") boolean enabled,
                       @Value("${ledgercore.outbox.max-attempts:10}") int maxAttempts,
                       MeterRegistry meterRegistry) {
        this.outboxEventRepository = outboxEventRepository;
        this.kafkaTemplate = kafkaTemplate;
        this.transactionTemplate = transactionTemplate;
        this.clock = clock;
        this.enabled = enabled;
        this.maxAttempts = maxAttempts;
        this.meterRegistry = meterRegistry;
    }

    public OutboxRelay(OutboxEventRepository outboxEventRepository,
                       KafkaTemplate<String, String> kafkaTemplate,
                       TransactionTemplate transactionTemplate,
                       Clock clock,
                       boolean enabled,
                       int maxAttempts) {
        this(outboxEventRepository, kafkaTemplate, transactionTemplate, clock, enabled, maxAttempts, new SimpleMeterRegistry());
    }

    public OutboxRelay(OutboxEventRepository outboxEventRepository,
                       KafkaTemplate<String, String> kafkaTemplate,
                       TransactionTemplate transactionTemplate,
                       Clock clock,
                       boolean enabled) {
        this(outboxEventRepository, kafkaTemplate, transactionTemplate, clock, enabled, 10, new SimpleMeterRegistry());
    }

    public void setPostKafkaSendHook(Runnable postKafkaSendHook) {
        this.postKafkaSendHook = postKafkaSendHook;
    }

    @Scheduled(fixedDelayString = "${ledgercore.outbox.poll-interval:500ms}")
    public int pollAndPublish() {
        if (!enabled) {
            return 0;
        }

        try {
            Integer publishedCount = transactionTemplate.execute(status -> {
                List<OutboxEvent> events = outboxEventRepository.findOldestUnpublishedForUpdate(BATCH_SIZE);
                if (events.isEmpty()) {
                    return 0;
                }

                int count = 0;
                for (OutboxEvent event : events) {
                    try {
                        ProducerRecord<String, String> record = new ProducerRecord<>(
                                KafkaConfig.TRANSFERS_TOPIC,
                                event.getPartitionKey(),
                                event.getPayload()
                        );
                        record.headers().add("eventId", event.getId().toString().getBytes(StandardCharsets.UTF_8));
                        record.headers().add("eventType", event.getEventType().getBytes(StandardCharsets.UTF_8));
                        record.headers().add("schemaVersion", String.valueOf(event.getSchemaVersion()).getBytes(StandardCharsets.UTF_8));

                        // Bounded timeout (5 seconds) waiting for broker acknowledgment
                        kafkaTemplate.send(record).get(ACK_TIMEOUT_SECONDS, TimeUnit.SECONDS);

                        if (postKafkaSendHook != null) {
                            postKafkaSendHook.run();
                        }

                        Instant now = clock.instant();
                        event.setPublishedAt(now);
                        outboxEventRepository.save(event);
                        meterRegistry.counter("ledgercore.outbox.published.total").increment();
                        count++;
                    } catch (Exception ex) {
                        String sanitizedError = sanitizeError(ex.getMessage());
                        int nextAttempts = event.getAttempts() + 1;
                        event.setAttempts(nextAttempts);
                        event.setLastError(sanitizedError);
                        if (nextAttempts >= maxAttempts) {
                            event.setQuarantinedAt(clock.instant());
                            outboxEventRepository.save(event);
                            meterRegistry.counter("ledgercore.outbox.quarantined.total").increment();
                            log.error("Outbox event quarantined after reaching max attempts: eventId={}", event.getId());
                            // Skip poison event so the batch does not stall
                            continue;
                        } else {
                            log.warn("Failed to publish outbox event {}: {}", event.getId(), ex.getMessage());
                            outboxEventRepository.save(event);
                            // Stop batch and back off on transient failure
                            break;
                        }
                    }
                }
                return count;
            });
            return publishedCount != null ? publishedCount : 0;
        } catch (Exception e) {
            log.error("Outbox relay batch execution error: {}", e.getMessage());
            return 0;
        }
    }

    private String sanitizeError(String msg) {
        if (msg == null) {
            return "Unknown error";
        }
        String cleaned = msg.replace("\n", " ").replace("\r", " ").trim();
        if (cleaned.length() > 200) {
            return cleaned.substring(0, 200);
        }
        return cleaned;
    }
}
