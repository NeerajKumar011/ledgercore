package com.ledgercore.freeze;

import com.ledgercore.TestcontainersConfiguration;
import com.ledgercore.account.Account;
import com.ledgercore.account.AccountRepository;
import com.ledgercore.account.AccountService;
import com.ledgercore.account.AccountStatus;
import com.ledgercore.api.AuthTestHelper;
import com.ledgercore.audit.AuditEvent;
import com.ledgercore.audit.AuditRepository;
import com.ledgercore.outbox.KafkaConfig;
import com.ledgercore.transfer.TransferCommand;
import com.ledgercore.transfer.TransferResult;
import com.ledgercore.transfer.TransferService;
import com.ledgercore.transfer.TransferStatus;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.ConsumerRecords;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.kafka.core.KafkaTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.Collections;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(TestcontainersConfiguration.class)
class AlertBlockedFreezeIntegrationTest {

    @Value("${local.server.port}")
    private int port;

    @Autowired
    private KafkaTemplate<String, String> kafkaTemplate;

    @Autowired
    private AccountService accountService;

    @Autowired
    private AccountRepository accountRepository;

    @Autowired
    private TransferService transferService;

    @Autowired
    private AuditRepository auditRepository;

    @Autowired
    private AuthTestHelper authHelper;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    private final ObjectMapper objectMapper = new ObjectMapper();
    private final HttpClient httpClient = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5))
            .build();

    @Test
    @DisplayName("Contract sample alert-blocked.json parses cleanly and matches SHA-256 in CHECKSUMS.txt")
    void contractSample_parsesAndChecksumMatches() throws Exception {
        Path samplePath = Path.of("src/test/resources/contract/alert-blocked.json");
        Path checksumPath = Path.of("src/test/resources/contract/CHECKSUMS.txt");

        byte[] sampleBytes = Files.readAllBytes(samplePath);
        String actualSha256 = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(sampleBytes));
        String checksumContent = Files.readString(checksumPath).trim();
        assertThat(checksumContent).startsWith(actualSha256);

        JsonNode root = objectMapper.readTree(sampleBytes);
        assertThat(root.get("schemaVersion").asInt()).isEqualTo(1);
        assertThat(root.get("eventType").asString()).isEqualTo("AlertBlocked");
        assertThat(UUID.fromString(root.get("eventId").asString())).isNotNull();
        assertThat(UUID.fromString(root.get("alertId").asString())).isNotNull();
        assertThat(UUID.fromString(root.get("transferId").asString())).isNotNull();
        assertThat(UUID.fromString(root.get("accountId").asString())).isNotNull();
    }

    @Test
    @DisplayName("AlertBlocked freezes account once, blocks transfers, unfreezes via admin, and ignores redelivery")
    void alertBlocked_freezeDeduplicateTransferBlockUnfreezeAndRedelivery() throws Exception {
        AuthTestHelper.TestUser admin = authHelper.createAdmin("freeze-admin");
        AuthTestHelper.TestUser senderUser = authHelper.createCustomer("freeze-sender");
        AuthTestHelper.TestUser receiverUser = authHelper.createCustomer("freeze-receiver");

        Account sender = accountService.openAccount(senderUser.user().getId().toString(), "USD", 50_000L, senderUser.user().getId());
        Account receiver = accountService.openAccount(receiverUser.user().getId().toString(), "USD", 10_000L, receiverUser.user().getId());

        UUID eventId = UUID.randomUUID();
        UUID alertId = UUID.randomUUID();
        UUID decidedByUuid = admin.user().getId();

        String decisionJson = buildDecisionJson(eventId, 1, "AlertBlocked", alertId, UUID.randomUUID(),
                sender.getId(), decidedByUuid.toString(), "ANALYST");

        // Send duplicate events with same eventId
        kafkaTemplate.send(KafkaConfig.DECISIONS_TOPIC, sender.getId().toString(), decisionJson).get();
        kafkaTemplate.send(KafkaConfig.DECISIONS_TOPIC, sender.getId().toString(), decisionJson).get();

        // Wait for consumer to freeze sender
        awaitAccountStatus(sender.getId(), AccountStatus.FROZEN);

        // Verify processed_decision_events has 1 row and ACCOUNT_FROZEN audited once
        Integer processedCount = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM processed_decision_events WHERE event_id = ?", Integer.class, eventId);
        assertThat(processedCount).isEqualTo(1);

        // Give second duplicate a moment to be processed and ignored
        Thread.sleep(500);
        List<AuditEvent> frozenAudits = auditRepository.findAll().stream()
                .filter(e -> "ACCOUNT_FROZEN".equals(e.getAction()) && sender.getId().toString().equals(e.getTargetId()))
                .toList();
        assertThat(frozenAudits).hasSize(1);
        AuditEvent audit = frozenAudits.getFirst();
        assertThat(audit.getActorUserId()).isEqualTo(decidedByUuid);
        assertThat(audit.getDetails()).contains(alertId.toString(), eventId.toString(), decidedByUuid.toString());

        // Transfer FROM frozen account -> FAILED, balances unchanged
        TransferResult fromFrozen = transferService.execute(new TransferCommand(
                "from-frozen-" + UUID.randomUUID(), sender.getId(), receiver.getId(), 5_000L, "USD"));
        assertThat(fromFrozen.status()).isEqualTo(TransferStatus.FAILED);
        assertThat(accountRepository.findById(sender.getId()).orElseThrow().getBalanceMinor()).isEqualTo(50_000L);
        assertThat(accountRepository.findById(receiver.getId()).orElseThrow().getBalanceMinor()).isEqualTo(10_000L);

        // Transfer TO frozen account -> FAILED, balances unchanged
        TransferResult toFrozen = transferService.execute(new TransferCommand(
                "to-frozen-" + UUID.randomUUID(), receiver.getId(), sender.getId(), 2_000L, "USD"));
        assertThat(toFrozen.status()).isEqualTo(TransferStatus.FAILED);
        assertThat(accountRepository.findById(sender.getId()).orElseThrow().getBalanceMinor()).isEqualTo(50_000L);
        assertThat(accountRepository.findById(receiver.getId()).orElseThrow().getBalanceMinor()).isEqualTo(10_000L);

        // Non-admin cannot unfreeze -> 403
        HttpResponse<String> custUnfreeze = postEmpty("/api/v1/admin/accounts/" + sender.getId() + "/unfreeze", senderUser.token());
        assertThat(custUnfreeze.statusCode()).isEqualTo(403);

        // Admin unfreeze on unknown account -> 404
        HttpResponse<String> unknownUnfreeze = postEmpty("/api/v1/admin/accounts/" + UUID.randomUUID() + "/unfreeze", admin.token());
        assertThat(unknownUnfreeze.statusCode()).isEqualTo(404);

        // Admin unfreeze on ACTIVE account -> 409
        HttpResponse<String> activeUnfreeze = postEmpty("/api/v1/admin/accounts/" + receiver.getId() + "/unfreeze", admin.token());
        assertThat(activeUnfreeze.statusCode()).isEqualTo(409);

        // Admin unfreezes frozen sender -> 200 ACTIVE + ACCOUNT_UNFROZEN audited
        HttpResponse<String> unfreezeRes = postEmpty("/api/v1/admin/accounts/" + sender.getId() + "/unfreeze", admin.token());
        assertThat(unfreezeRes.statusCode()).isEqualTo(200);
        assertThat(accountRepository.findById(sender.getId()).orElseThrow().getStatus()).isEqualTo(AccountStatus.ACTIVE);

        List<AuditEvent> unfrozenAudits = auditRepository.findAll().stream()
                .filter(e -> "ACCOUNT_UNFROZEN".equals(e.getAction()) && sender.getId().toString().equals(e.getTargetId()))
                .toList();
        assertThat(unfrozenAudits).hasSize(1);

        // Transfers work again after unfreeze
        TransferResult afterUnfreeze = transferService.execute(new TransferCommand(
                "after-unfreeze-" + UUID.randomUUID(), sender.getId(), receiver.getId(), 5_000L, "USD"));
        assertThat(afterUnfreeze.status()).isEqualTo(TransferStatus.COMPLETED);
        assertThat(accountRepository.findById(sender.getId()).orElseThrow().getBalanceMinor()).isEqualTo(45_000L);
        assertThat(accountRepository.findById(receiver.getId()).orElseThrow().getBalanceMinor()).isEqualTo(15_000L);

        // Redelivery of old eventId must NOT re-freeze the account
        kafkaTemplate.send(KafkaConfig.DECISIONS_TOPIC, sender.getId().toString(), decisionJson).get();
        Thread.sleep(800);
        assertThat(accountRepository.findById(sender.getId()).orElseThrow().getStatus()).isEqualTo(AccountStatus.ACTIVE);
    }

    @Test
    @DisplayName("SYSTEM account is never frozen by AlertBlocked")
    void alertBlocked_systemAccountNeverFrozen() throws Exception {
        Account systemAccount = accountService.getOrCreateFundingAccount("USD");
        UUID eventId = UUID.randomUUID();
        String decisionJson = buildDecisionJson(eventId, 1, "AlertBlocked", UUID.randomUUID(), UUID.randomUUID(),
                systemAccount.getId(), "analyst-1", "ANALYST");

        kafkaTemplate.send(KafkaConfig.DECISIONS_TOPIC, systemAccount.getId().toString(), decisionJson).get();

        long deadline = System.currentTimeMillis() + 10_000L;
        Integer count = 0;
        while (System.currentTimeMillis() < deadline) {
            count = jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM processed_decision_events WHERE event_id = ?", Integer.class, eventId);
            if (count != null && count == 1) {
                break;
            }
            Thread.sleep(100);
        }
        assertThat(count).isEqualTo(1);
        assertThat(accountRepository.findById(systemAccount.getId()).orElseThrow().getStatus())
                .isEqualTo(AccountStatus.ACTIVE);
    }

    @Test
    @DisplayName("Bad AlertBlocked message (malformed JSON / unsupported version) is routed to DLT")
    void alertBlocked_badMessageRoutesToDlt() throws Exception {
        String marker = "malformed-" + UUID.randomUUID();
        String badJson = "{invalid-json-" + marker;

        try (KafkaConsumer<String, String> dltConsumer = createDltConsumer()) {
            dltConsumer.subscribe(Collections.singletonList(KafkaConfig.DECISIONS_DLT_TOPIC));
            dltConsumer.poll(Duration.ofMillis(200));

            kafkaTemplate.send(KafkaConfig.DECISIONS_TOPIC, "bad-key", badJson).get();

            boolean foundInDlt = false;
            long deadline = System.currentTimeMillis() + 15_000L;
            while (System.currentTimeMillis() < deadline && !foundInDlt) {
                ConsumerRecords<String, String> records = dltConsumer.poll(Duration.ofMillis(300));
                for (ConsumerRecord<String, String> rec : records) {
                    if (badJson.equals(rec.value())) {
                        foundInDlt = true;
                        break;
                    }
                }
            }
            assertThat(foundInDlt).isTrue();
        }
    }

    private void awaitAccountStatus(UUID accountId, AccountStatus expectedStatus) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 15_000L;
        while (System.currentTimeMillis() < deadline) {
            AccountStatus current = accountRepository.findById(accountId).orElseThrow().getStatus();
            if (current == expectedStatus) {
                return;
            }
            Thread.sleep(100);
        }
        assertThat(accountRepository.findById(accountId).orElseThrow().getStatus()).isEqualTo(expectedStatus);
    }

    private KafkaConsumer<String, String> createDltConsumer() {
        String bootstrapServers = TestcontainersConfiguration.getSharedKafka().getBootstrapServers();
        return new KafkaConsumer<>(Map.of(
                ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, bootstrapServers,
                ConsumerConfig.GROUP_ID_CONFIG, "dlt-test-" + UUID.randomUUID(),
                ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest",
                ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class,
                ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class
        ));
    }

    private HttpResponse<String> postEmpty(String path, String token) throws Exception {
        HttpRequest req = HttpRequest.newBuilder()
                .uri(URI.create("http://127.0.0.1:" + port + path))
                .header("Authorization", "Bearer " + token)
                .POST(HttpRequest.BodyPublishers.noBody())
                .build();
        return httpClient.send(req, HttpResponse.BodyHandlers.ofString());
    }

    private String buildDecisionJson(
            UUID eventId,
            int schemaVersion,
            String eventType,
            UUID alertId,
            UUID transferId,
            UUID accountId,
            String decidedBy,
            String decidedByRole) throws Exception {
        return objectMapper.writeValueAsString(Map.of(
                "eventId", eventId.toString(),
                "schemaVersion", schemaVersion,
                "eventType", eventType,
                "alertId", alertId.toString(),
                "transferId", transferId.toString(),
                "accountId", accountId.toString(),
                "decidedBy", decidedBy,
                "decidedByRole", decidedByRole,
                "decidedAt", "2026-12-23T10:15:30Z"
        ));
    }
}
