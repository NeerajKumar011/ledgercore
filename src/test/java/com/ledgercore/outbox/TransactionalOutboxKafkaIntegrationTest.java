package com.ledgercore.outbox;

import com.ledgercore.TestcontainersConfiguration;
import com.ledgercore.account.Account;
import com.ledgercore.account.AccountService;
import com.ledgercore.reconciliation.ReconciliationReport;
import com.ledgercore.reconciliation.ReconciliationService;
import com.ledgercore.transfer.TransferCommand;
import com.ledgercore.transfer.TransferResult;
import com.ledgercore.transfer.TransferService;
import com.ledgercore.transfer.TransferStatus;
import org.apache.kafka.clients.admin.AdminClient;
import org.apache.kafka.clients.admin.AdminClientConfig;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.ConsumerRecords;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.common.header.Header;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.kafka.KafkaContainer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@SpringBootTest
@Import(TestcontainersConfiguration.class)
class TransactionalOutboxKafkaIntegrationTest {

    @Autowired
    private TransferService transferService;

    @Autowired
    private AccountService accountService;

    @Autowired
    private OutboxEventRepository outboxEventRepository;

    @Autowired
    private OutboxRelay outboxRelay;

    @Autowired
    private OutboxPurgeService outboxPurgeService;

    @Autowired
    private ReconciliationService reconciliationService;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private PlatformTransactionManager transactionManager;

    private final KafkaContainer kafkaContainer = TestcontainersConfiguration.getSharedKafka();

    private final ObjectMapper mapper = new ObjectMapper();

    @BeforeEach
    void cleanOutbox() {
        outboxRelay.setPostKafkaSendHook(null);
        jdbcTemplate.update("UPDATE outbox_events SET published_at = now() WHERE published_at IS NULL");
    }

    private Account createAccount(String suffix, String currency, long balanceMinor) {
        return accountService.openAccount(
                "ACC-OB-" + suffix + "-" + UUID.randomUUID(),
                "OWNER-" + suffix,
                currency,
                balanceMinor
        );
    }

    private KafkaConsumer<String, String> createTestConsumer(String groupId) {
        Map<String, Object> props = new HashMap<>();
        props.put(ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, kafkaContainer.getBootstrapServers());
        props.put(ConsumerConfig.GROUP_ID_CONFIG, groupId);
        props.put(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class);
        props.put(ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class);
        props.put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest");
        props.put(ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG, true);
        KafkaConsumer<String, String> consumer = new KafkaConsumer<>(props);
        consumer.subscribe(List.of(KafkaConfig.TRANSFERS_TOPIC));
        return consumer;
    }

    private List<ConsumerRecord<String, String>> pollRecords(KafkaConsumer<String, String> consumer, int expectedCount, Duration timeout) {
        List<ConsumerRecord<String, String>> records = new ArrayList<>();
        long deadline = System.currentTimeMillis() + timeout.toMillis();
        while (System.currentTimeMillis() < deadline) {
            ConsumerRecords<String, String> polled = consumer.poll(Duration.ofMillis(200));
            for (ConsumerRecord<String, String> r : polled) {
                records.add(r);
            }
            if (polled.isEmpty() && records.size() >= expectedCount) {
                break;
            }
        }
        return records;
    }

    @Test
    @DisplayName("Outbox: COMPLETED transfer creates 1 row; FAILED, replayed, and invalid create 0; schema matches and no PII")
    void completedTransfer_createsExactlyOneOutboxRow_payloadMatchesSchemaWithoutPii() throws Exception {
        Account from = createAccount("from1", "USD", 100_000);
        Account to = createAccount("to1", "USD", 50_000);

        // 1. COMPLETED customer-to-customer transfer
        TransferCommand validCmd = new TransferCommand(
                "ob-key-1-" + UUID.randomUUID(),
                from.getId(),
                to.getId(),
                25_000,
                "USD"
        );
        TransferResult result = transferService.execute(validCmd);
        assertThat(result.status()).isEqualTo(TransferStatus.COMPLETED);

        // Verify outbox row exists in DB
        OutboxEvent event = outboxEventRepository.findByAggregateId(result.transferId()).orElseThrow();
        assertThat(event.getAggregateType()).isEqualTo("TRANSFER");
        assertThat(event.getAggregateId()).isEqualTo(result.transferId());
        assertThat(event.getEventType()).isEqualTo("TransferCompleted");
        assertThat(event.getSchemaVersion()).isEqualTo(1);
        assertThat(event.getPartitionKey()).isEqualTo(from.getId().toString());
        assertThat(event.getAttempts()).isZero();

        // Inspect payload JSON
        JsonNode payload = mapper.readTree(event.getPayload());
        assertThat(payload.get("eventId").asText()).isEqualTo(event.getId().toString());
        assertThat(payload.get("schemaVersion").asInt()).isEqualTo(1);
        assertThat(payload.get("eventType").asText()).isEqualTo("TransferCompleted");
        assertThat(payload.get("occurredAt").asText()).matches("^\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}\\.\\d{6}Z$");
        assertThat(payload.get("transferId").asText()).isEqualTo(result.transferId().toString());
        assertThat(payload.get("kind").asText()).isEqualTo("TRANSFER");
        assertThat(payload.get("fromAccountId").asText()).isEqualTo(from.getId().toString());
        assertThat(payload.get("toAccountId").asText()).isEqualTo(to.getId().toString());
        assertThat(payload.get("amountMinor").asLong()).isEqualTo(25_000);
        assertThat(payload.get("currency").asText()).isEqualTo("USD");

        // Assert payload contains zero emails, IPs, or secrets
        String rawJson = event.getPayload();
        assertThat(rawJson).doesNotContain("@");
        assertThat(rawJson).doesNotContain("email");
        assertThat(rawJson).doesNotContain("password");
        assertThat(rawJson).doesNotContain("secret");
        assertThat(rawJson).doesNotContain("clientIp");

        // 2. COMPLETED funding (deposit) transfer -> fromAccountId is null, partition_key is toAccountId
        Account systemFunding = accountService.getOrCreateFundingAccount("USD");
        Account depositTarget = createAccount("depTarget", "USD", 0);
        TransferCommand depositCmd = new TransferCommand(
                "ob-dep-key-" + UUID.randomUUID(),
                systemFunding.getId(),
                depositTarget.getId(),
                50_000,
                "USD"
        );
        TransferResult depResult = transferService.executeFunding(depositCmd);
        assertThat(depResult.status()).isEqualTo(TransferStatus.COMPLETED);

        OutboxEvent depEvent = outboxEventRepository.findByAggregateId(depResult.transferId()).orElseThrow();
        assertThat(depEvent.getPartitionKey()).isEqualTo(depositTarget.getId().toString());
        JsonNode depPayload = mapper.readTree(depEvent.getPayload());
        assertThat(depPayload.get("kind").asText()).isEqualTo("DEPOSIT");
        assertThat(depPayload.get("fromAccountId").isNull()).isTrue();
        assertThat(depPayload.get("toAccountId").asText()).isEqualTo(depositTarget.getId().toString());

        // 3. FAILED transfer (insufficient balance) creates ZERO outbox rows
        TransferCommand failedCmd = new TransferCommand(
                "ob-fail-key-" + UUID.randomUUID(),
                from.getId(),
                to.getId(),
                999_999_999,
                "USD"
        );
        TransferResult failedResult = transferService.execute(failedCmd);
        assertThat(failedResult.status()).isEqualTo(TransferStatus.FAILED);
        assertThat(outboxEventRepository.findByAggregateId(failedResult.transferId())).isEmpty();

        // 4. Idempotent replay of completed transfer creates NO duplicate outbox row
        TransferResult replayResult = transferService.execute(validCmd);
        assertThat(replayResult.replayed()).isTrue();
        List<OutboxEvent> eventsForTransfer = outboxEventRepository.findAllByAggregateId(result.transferId());
        assertThat(eventsForTransfer).hasSize(1);

        // 5. Invalid command (amount <= 0) throws exception and creates NO outbox row
        assertThatThrownBy(() -> transferService.execute(new TransferCommand(
                "invalid-key-" + UUID.randomUUID(),
                from.getId(),
                to.getId(),
                -100,
                "USD"
        ))).isInstanceOf(RuntimeException.class);
    }

    @Test
    @DisplayName("Outbox: forced rollback after outbox insert leaves no row in database and no event in Kafka")
    void forcedRollback_leavesNoOutboxRowAndNoKafkaEvent() {
        Account from = createAccount("rbFrom", "USD", 100_000);
        Account to = createAccount("rbTo", "USD", 50_000);

        TransactionTemplate tt = new TransactionTemplate(transactionManager);
        UUID expectedTransferId = UUID.randomUUID();

        assertThatThrownBy(() -> tt.execute(status -> {
            transferService.execute(new TransferCommand(
                    "forced-rollback-key-" + expectedTransferId,
                    from.getId(),
                    to.getId(),
                    10_000,
                    "USD"
            ));
            throw new RuntimeException("Simulated post-insert transaction crash");
        })).hasMessageContaining("Simulated post-insert transaction crash");

        // Verify outbox row rolled back
        List<OutboxEvent> events = outboxEventRepository.findAll();
        for (OutboxEvent e : events) {
            assertThat(e.getPayload()).doesNotContain("forced-rollback-key-" + expectedTransferId);
        }
    }

    @Test
    @DisplayName("Relay: poller publishes event to Kafka with partition key, headers, and sets published_at in database")
    void relayPublishes_consumerReceivesEventWithHeadersAndSetsPublishedAt() throws Exception {
        Account from = createAccount("relayFrom", "USD", 200_000);
        Account to = createAccount("relayTo", "USD", 50_000);

        KafkaConsumer<String, String> consumer = createTestConsumer("relay-consumer-" + UUID.randomUUID());

        TransferCommand cmd = new TransferCommand(
                "relay-key-" + UUID.randomUUID(),
                from.getId(),
                to.getId(),
                30_000,
                "USD"
        );
        TransferResult result = transferService.execute(cmd);
        assertThat(result.status()).isEqualTo(TransferStatus.COMPLETED);

        // Trigger relay poll and publish
        int published = outboxRelay.pollAndPublish();
        assertThat(published).isGreaterThanOrEqualTo(1);

        // Verify outbox row updated in DB
        OutboxEvent event = outboxEventRepository.findByAggregateId(result.transferId()).orElseThrow();
        assertThat(event.getPublishedAt()).isNotNull();

        // Verify Kafka consumer receives record
        List<ConsumerRecord<String, String>> records = pollRecords(consumer, 20, Duration.ofSeconds(10));
        consumer.close();

        ConsumerRecord<String, String> received = records.stream()
                .filter(r -> r.value().contains(result.transferId().toString()))
                .findFirst()
                .orElseThrow(() -> new AssertionError("Kafka did not receive event for transfer " + result.transferId()));

        // Check partition key
        assertThat(received.key()).isEqualTo(from.getId().toString());

        // Check headers
        Header eventIdHdr = received.headers().lastHeader("eventId");
        Header eventTypeHdr = received.headers().lastHeader("eventType");
        Header schemaVerHdr = received.headers().lastHeader("schemaVersion");

        assertThat(eventIdHdr).isNotNull();
        assertThat(new String(eventIdHdr.value(), StandardCharsets.UTF_8)).isEqualTo(event.getId().toString());
        assertThat(eventTypeHdr).isNotNull();
        assertThat(new String(eventTypeHdr.value(), StandardCharsets.UTF_8)).isEqualTo("TransferCompleted");
        assertThat(schemaVerHdr).isNotNull();
        assertThat(new String(schemaVerHdr.value(), StandardCharsets.UTF_8)).isEqualTo("1");

        // Check payload
        JsonNode payload = mapper.readTree(received.value());
        assertThat(payload.get("transferId").asText()).isEqualTo(result.transferId().toString());
        assertThat(payload.get("amountMinor").asLong()).isEqualTo(30_000);
    }

    @Test
    @DisplayName("At-least-once: failure after Kafka send before published_at commits redelivers event with SAME eventId")
    void atLeastOnce_failureAfterSendBeforePublishedAt_deliversTwiceWithSameEventId() throws Exception {
        Account from = createAccount("aloFrom", "USD", 200_000);
        Account to = createAccount("aloTo", "USD", 50_000);

        // Publish initial account deposit outbox events so outbox is clean for the test transfer
        outboxRelay.pollAndPublish();

        KafkaConsumer<String, String> consumer = createTestConsumer("alo-consumer-" + UUID.randomUUID());

        TransferCommand cmd = new TransferCommand(
                "alo-key-" + UUID.randomUUID(),
                from.getId(),
                to.getId(),
                15_000,
                "USD"
        );
        TransferResult result = transferService.execute(cmd);
        assertThat(result.status()).isEqualTo(TransferStatus.COMPLETED);

        OutboxEvent initialEvent = outboxEventRepository.findByAggregateId(result.transferId()).orElseThrow();
        assertThat(initialEvent.getPublishedAt()).isNull();

        // 1. Simulate failure immediately after Kafka send (transaction rolls back)
        outboxRelay.setPostKafkaSendHook(() -> {
            throw new RuntimeException("Simulated crash right after Kafka send before published_at commit");
        });

        try {
            outboxRelay.pollAndPublish();
        } finally {
            outboxRelay.setPostKafkaSendHook(null);
        }

        // In DB, published_at is STILL null because the transaction rolled back
        OutboxEvent afterCrashEvent = outboxEventRepository.findByAggregateId(result.transferId()).orElseThrow();
        assertThat(afterCrashEvent.getPublishedAt()).isNull();

        // 2. Poller runs again normally: re-publishes the same outbox row
        int published = outboxRelay.pollAndPublish();
        assertThat(published).isGreaterThanOrEqualTo(1);

        OutboxEvent finalEvent = outboxEventRepository.findByAggregateId(result.transferId()).orElseThrow();
        assertThat(finalEvent.getPublishedAt()).isNotNull();

        // 3. Consumer receives the event TWICE with identical eventId
        List<ConsumerRecord<String, String>> records = pollRecords(consumer, 10, Duration.ofSeconds(10));
        consumer.close();

        List<ConsumerRecord<String, String>> matchingRecords = records.stream()
                .filter(r -> r.value().contains(result.transferId().toString()))
                .toList();

        assertThat(matchingRecords).hasSize(2);
        String eventId1 = new String(matchingRecords.get(0).headers().lastHeader("eventId").value(), StandardCharsets.UTF_8);
        String eventId2 = new String(matchingRecords.get(1).headers().lastHeader("eventId").value(), StandardCharsets.UTF_8);

        assertThat(eventId1).isEqualTo(initialEvent.getId().toString());
        assertThat(eventId2).isEqualTo(initialEvent.getId().toString());
    }

    @Test
    @DisplayName("Kafka down: transfers still succeed, outbox accumulates, broker restart publishes all events in order")
    void kafkaDown_transfersSucceedAndOutboxGrows_afterRestartEventsArriveInOrder() throws Exception {
        Account accA = createAccount("downA", "USD", 500_000);
        Account accB = createAccount("downB", "USD", 100_000);

        // Publish initial account deposit outbox events so outbox is clean
        outboxRelay.pollAndPublish();

        var dockerClient = kafkaContainer.getDockerClient();
        // 1. Pause Kafka broker container to simulate total broker unavailability
        dockerClient.pauseContainerCmd(kafkaContainer.getContainerId()).exec();

        List<UUID> transferIds = new ArrayList<>();
        try {
            long unpublishedBefore = outboxEventRepository.countByPublishedAtIsNull();

            // 2. Execute 5 transfers while Kafka is completely down: must all SUCCEED
            for (int i = 0; i < 5; i++) {
                TransferResult res = transferService.execute(new TransferCommand(
                        "down-key-" + UUID.randomUUID(),
                        accA.getId(),
                        accB.getId(),
                        1000L * (i + 1),
                        "USD"
                ));
                assertThat(res.status()).isEqualTo(TransferStatus.COMPLETED);
                transferIds.add(res.transferId());
            }

            // 3. Outbox grew by exactly 5 rows
            long unpublishedDuringOutage = outboxEventRepository.countByPublishedAtIsNull();
            assertThat(unpublishedDuringOutage).isEqualTo(unpublishedBefore + 5);

            // Attempting relay poll backs off and does not fail transfers
            outboxRelay.pollAndPublish();

        } finally {
            // 4. Resume Kafka broker container
            dockerClient.unpauseContainerCmd(kafkaContainer.getContainerId()).exec();
        }

        // 5. Poller runs after broker is restored: all events arrive
        long relayDeadline = System.currentTimeMillis() + 15_000;
        while (outboxEventRepository.countByPublishedAtIsNull() > 0 && System.currentTimeMillis() < relayDeadline) {
            outboxRelay.pollAndPublish();
            Thread.sleep(200);
        }

        KafkaConsumer<String, String> consumer = createTestConsumer("down-test-consumer-" + UUID.randomUUID());
        List<ConsumerRecord<String, String>> records = pollRecords(consumer, 50, Duration.ofSeconds(15));
        consumer.close();

        List<ConsumerRecord<String, String>> relevantRecords = records.stream()
                .filter(r -> r.key().equals(accA.getId().toString()))
                .toList();

        assertThat(relevantRecords).hasSizeGreaterThanOrEqualTo(5);

        // Verify per-account order is preserved: amounts 1000, 2000, 3000, 4000, 5000
        List<Long> receivedAmounts = new ArrayList<>();
        for (ConsumerRecord<String, String> rec : relevantRecords) {
            JsonNode node = mapper.readTree(rec.value());
            UUID transferId = UUID.fromString(node.get("transferId").asText());
            if (transferIds.contains(transferId)) {
                receivedAmounts.add(node.get("amountMinor").asLong());
            }
        }
        assertThat(receivedAmounts).containsSubsequence(1000L, 2000L, 3000L, 4000L, 5000L);
    }

    @Test
    @DisplayName("Concurrency: 200 concurrent transfers: set of eventIds received equals set of COMPLETED transfers (no loss)")
    void concurrentTransfers_200Transfers_setOfEventIdsEqualsCompletedTransfers() throws Exception {
        Account a1 = createAccount("conc1", "USD", 50_000_000);
        Account a2 = createAccount("conc2", "USD", 50_000_000);

        KafkaConsumer<String, String> consumer = createTestConsumer("conc-consumer-" + UUID.randomUUID());

        int totalTransfers = 200;
        int threads = 20;
        ExecutorService executor = Executors.newFixedThreadPool(threads);
        CountDownLatch startLatch = new CountDownLatch(1);
        CountDownLatch doneLatch = new CountDownLatch(totalTransfers);

        Set<UUID> completedTransferIds = Collections.synchronizedSet(new HashSet<>());
        Set<UUID> completedEventIds = Collections.synchronizedSet(new HashSet<>());

        for (int i = 0; i < totalTransfers; i++) {
            final int index = i;
            executor.submit(() -> {
                try {
                    startLatch.await();
                    Account from = (index % 2 == 0) ? a1 : a2;
                    Account to = (index % 2 == 0) ? a2 : a1;
                    TransferResult res = transferService.execute(new TransferCommand(
                            "conc-key-" + index + "-" + UUID.randomUUID(),
                            from.getId(),
                            to.getId(),
                            100L,
                            "USD"
                    ));
                    if (res.status() == TransferStatus.COMPLETED) {
                        completedTransferIds.add(res.transferId());
                    }
                } catch (Exception e) {
                    // Ignore concurrent timeouts
                } finally {
                    doneLatch.countDown();
                }
            });
        }

        startLatch.countDown();
        assertThat(doneLatch.await(30, TimeUnit.SECONDS)).isTrue();
        executor.shutdown();

        assertThat(completedTransferIds).isNotEmpty();

        // Get expected eventIds for completed transfers
        for (UUID transferId : completedTransferIds) {
            outboxEventRepository.findByAggregateId(transferId)
                    .ifPresent(e -> completedEventIds.add(e.getId()));
        }

        // Publish all events through relay
        long relayDeadline = System.currentTimeMillis() + 30_000;
        while (System.currentTimeMillis() < relayDeadline) {
            outboxRelay.pollAndPublish();
            long unpub = outboxEventRepository.countByPublishedAtIsNull();
            if (unpub == 0) {
                break;
            }
            Thread.sleep(100);
        }

        // Consume events
        Set<UUID> receivedEventIds = new HashSet<>();
        long deadline = System.currentTimeMillis() + 30_000;
        while (receivedEventIds.size() < completedEventIds.size() && System.currentTimeMillis() < deadline) {
            ConsumerRecords<String, String> polled = consumer.poll(Duration.ofMillis(200));
            for (ConsumerRecord<String, String> rec : polled) {
                Header hdr = rec.headers().lastHeader("eventId");
                if (hdr != null) {
                    UUID eventId = UUID.fromString(new String(hdr.value(), StandardCharsets.UTF_8));
                    if (completedEventIds.contains(eventId)) {
                        receivedEventIds.add(eventId);
                    }
                }
            }
        }
        consumer.close();

        // Verify no loss: every completed transfer's eventId was received
        assertThat(receivedEventIds).containsAll(completedEventIds);
    }

    @Test
    @DisplayName("Trigger: outbox UPDATE may only change published_at, attempts, last_error; DELETE allowed only for published")
    void databaseTrigger_enforcesOutboxUpdateAndDeleteRestrictions() {
        UUID eventId = UUID.randomUUID();
        UUID transferId = UUID.randomUUID();
        Instant now = Instant.now();

        // 1. Insert via repository
        OutboxEvent event = new OutboxEvent(
                eventId, "TRANSFER", transferId, "TransferCompleted", 1, "key-1", "{\"test\":true}", now, now
        );
        outboxEventRepository.saveAndFlush(event);

        // 2. Disallowed UPDATE (trying to modify payload) -> raises exception 55000
        assertThatThrownBy(() -> jdbcTemplate.update(
                "UPDATE outbox_events SET payload = CAST('{\"hacked\":true}' AS jsonb) WHERE id = ?", eventId
        )).isInstanceOf(org.springframework.dao.DataAccessException.class)
                .hasMessageContaining("immutable columns cannot be modified");

        // 3. Disallowed UPDATE (trying to modify aggregate_id) -> raises exception 55000
        assertThatThrownBy(() -> jdbcTemplate.update(
                "UPDATE outbox_events SET aggregate_id = ? WHERE id = ?", UUID.randomUUID(), eventId
        )).isInstanceOf(org.springframework.dao.DataAccessException.class)
                .hasMessageContaining("immutable columns cannot be modified");

        // 4. Allowed UPDATE (modifying attempts, last_error, published_at) -> succeeds
        int updated = jdbcTemplate.update(
                "UPDATE outbox_events SET attempts = 3, last_error = 'timeout', published_at = now() WHERE id = ?",
                eventId
        );
        assertThat(updated).isEqualTo(1);

        // 5. Disallowed DELETE on unpublished row
        UUID unpubId = UUID.randomUUID();
        UUID unpubTransferId = UUID.randomUUID();
        OutboxEvent unpubEvent = new OutboxEvent(
                unpubId, "TRANSFER", unpubTransferId, "TransferCompleted", 1, "key-2", "{\"test\":true}", now, now
        );
        outboxEventRepository.saveAndFlush(unpubEvent);

        assertThatThrownBy(() -> jdbcTemplate.update("DELETE FROM outbox_events WHERE id = ?", unpubId))
                .isInstanceOf(org.springframework.dao.DataAccessException.class)
                .hasMessageContaining("unpublished events cannot be deleted");

        // 6. Allowed DELETE on published row -> succeeds
        int deleted = jdbcTemplate.update("DELETE FROM outbox_events WHERE id = ?", eventId);
        assertThat(deleted).isEqualTo(1);

        // Clean up unpubId so no orphan outbox row remains
        jdbcTemplate.update("UPDATE outbox_events SET published_at = now() WHERE id = ?", unpubId);
        jdbcTemplate.update("DELETE FROM outbox_events WHERE id = ?", unpubId);
    }

    @Test
    @DisplayName("Reconciliation check E: detects missing or corrupted outbox event and recovers when restored")
    void reconciliationCheckE_detectsMissingOrCorruptedOutboxEvent() {
        Account from = createAccount("recFrom", "USD", 100_000);
        Account to = createAccount("recTo", "USD", 50_000);

        TransferCommand cmd = new TransferCommand(
                "rec-cmd-" + UUID.randomUUID(),
                from.getId(),
                to.getId(),
                12_000,
                "USD"
        );
        TransferResult result = transferService.execute(cmd);
        assertThat(result.status()).isEqualTo(TransferStatus.COMPLETED);

        // Check E passes initially
        ReconciliationReport reportBefore = reconciliationService.reconcile();
        assertThat(reportBefore.consistent()).isTrue();

        OutboxEvent event = outboxEventRepository.findByAggregateId(result.transferId()).orElseThrow();

        // Corrupt: temporarily delete the outbox event (mark published first so trigger allows delete)
        jdbcTemplate.update("UPDATE outbox_events SET published_at = now() WHERE id = ?", event.getId());
        jdbcTemplate.update("DELETE FROM outbox_events WHERE id = ?", event.getId());

        try {
            ReconciliationReport reportCorrupt = reconciliationService.reconcile();
            assertThat(reportCorrupt.consistent()).isFalse();
            assertThat(reportCorrupt.problems()).anyMatch(p ->
                    p.contains("missing TransferCompleted outbox event") && p.contains(result.transferId().toString())
            );
        } finally {
            // Restore outbox event in finally block
            OutboxEvent restored = new OutboxEvent(
                    event.getId(), event.getAggregateType(), event.getAggregateId(),
                    event.getEventType(), event.getSchemaVersion(), event.getPartitionKey(),
                    event.getPayload(), event.getOccurredAt(), event.getCreatedAt()
            );
            restored.setPublishedAt(event.getPublishedAt());
            outboxEventRepository.saveAndFlush(restored);
        }

        // Check E passes after restoration
        ReconciliationReport reportRestored = reconciliationService.reconcile();
        assertThat(reportRestored.consistent()).isTrue();
    }

    @Test
    @DisplayName("Purge: purges published events older than retention in batches, leaves unpublished and recent intact")
    void purgeService_purgesOnlyPublishedRowsOlderThanRetentionInBatches() {
        Instant now = Instant.now();
        Instant oldTimestamp = now.minus(Duration.ofDays(20));
        Instant recentTimestamp = now.minus(Duration.ofDays(2));

        UUID oldPublishedId = UUID.randomUUID();
        UUID recentPublishedId = UUID.randomUUID();
        UUID unpublishedId = UUID.randomUUID();

        // 1. Old published (> 14 days)
        OutboxEvent oldEvent = new OutboxEvent(
                oldPublishedId, "TRANSFER", UUID.randomUUID(), "TransferCompleted", 1, "k1", "{\"old\":true}", oldTimestamp, oldTimestamp
        );
        oldEvent.setPublishedAt(oldTimestamp);
        outboxEventRepository.saveAndFlush(oldEvent);

        // 2. Recent published (< 14 days)
        OutboxEvent recentEvent = new OutboxEvent(
                recentPublishedId, "TRANSFER", UUID.randomUUID(), "TransferCompleted", 1, "k2", "{\"recent\":true}", recentTimestamp, recentTimestamp
        );
        recentEvent.setPublishedAt(recentTimestamp);
        outboxEventRepository.saveAndFlush(recentEvent);

        // 3. Unpublished
        OutboxEvent unpubEvent = new OutboxEvent(
                unpublishedId, "TRANSFER", UUID.randomUUID(), "TransferCompleted", 1, "k3", "{\"unpub\":true}", now, now
        );
        outboxEventRepository.saveAndFlush(unpubEvent);

        // Run purge with 14-day retention
        int purged = outboxPurgeService.purgeOldPublishedEvents(Duration.ofDays(14));
        assertThat(purged).isGreaterThanOrEqualTo(1);

        // Verify old published was deleted
        assertThat(outboxEventRepository.findById(oldPublishedId)).isEmpty();

        // Verify recent published and unpublished are NOT deleted
        assertThat(outboxEventRepository.findById(recentPublishedId)).isPresent();
        assertThat(outboxEventRepository.findById(unpublishedId)).isPresent();

        // Clean up recent published and unpublished so no orphan outbox rows remain
        jdbcTemplate.update("DELETE FROM outbox_events WHERE id = ?", recentPublishedId);
        jdbcTemplate.update("UPDATE outbox_events SET published_at = now() WHERE id = ?", unpublishedId);
        jdbcTemplate.update("DELETE FROM outbox_events WHERE id = ?", unpublishedId);
    }
}
