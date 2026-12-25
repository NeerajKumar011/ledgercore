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
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.ConsumerRecords;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.CannotCreateTransactionException;
import tools.jackson.databind.ObjectMapper;

import java.time.Duration;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;

@SpringBootTest
@Import(TestcontainersConfiguration.class)
@TestPropertySource(properties = {
        "ledgercore.freeze.transient-retry-initial-ms=50"
})
class AlertBlockedTransientRetryIntegrationTest {

    @Autowired
    private KafkaTemplate<String, String> kafkaTemplate;

    @Autowired
    private AccountService accountService;

    @Autowired
    private AccountRepository accountRepository;

    @MockitoSpyBean
    private ProcessedDecisionEventRepository processedDecisionEventRepository;

    @Autowired
    private AuditRepository auditRepository;

    @Autowired
    private AuthTestHelper authHelper;

    private final ObjectMapper objectMapper = new ObjectMapper();

    @Test
    @DisplayName("Transient DB failures (>4 times) retry with exponential backoff, freeze once, and never go to DLT")
    void transientFailuresMoreThanFourTimes_succeedsWithoutDlt() throws Exception {
        AuthTestHelper.TestUser customer = authHelper.createCustomer("transient-retry");
        Account account = accountService.openAccount(
                customer.user().getId().toString(), "USD", 25_000L, customer.user().getId());

        UUID accountId = account.getId();
        UUID eventId = UUID.randomUUID();
        UUID alertId = UUID.randomUUID();

        AtomicInteger attempts = new AtomicInteger(0);
        doAnswer(invocation -> {
            int n = attempts.incrementAndGet();
            if (n <= 3) {
                throw new CannotAcquireLockException("Simulated transient lock timeout #" + n);
            }
            if (n <= 5) {
                throw new CannotCreateTransactionException("Simulated transient connection failure #" + n);
            }
            return invocation.callRealMethod();
        }).when(processedDecisionEventRepository).insertIfAbsent(eq(eventId), any(), any(), any(), any());

        String decisionJson = objectMapper.writeValueAsString(Map.of(
                "eventId", eventId.toString(),
                "schemaVersion", 1,
                "eventType", "AlertBlocked",
                "alertId", alertId.toString(),
                "transferId", UUID.randomUUID().toString(),
                "accountId", accountId.toString(),
                "decidedBy", "analyst-1",
                "decidedByRole", "ANALYST",
                "decidedAt", "2026-12-23T10:15:30Z"
        ));

        kafkaTemplate.send(KafkaConfig.DECISIONS_TOPIC, accountId.toString(), decisionJson).get();

        long deadline = System.currentTimeMillis() + 30_000L;
        while (System.currentTimeMillis() < deadline) {
            if (accountRepository.findById(accountId).orElseThrow().getStatus() == AccountStatus.FROZEN) {
                break;
            }
            Thread.sleep(100);
        }

        assertThat(attempts.get()).isGreaterThanOrEqualTo(6);
        assertThat(accountRepository.findById(accountId).orElseThrow().getStatus())
                .isEqualTo(AccountStatus.FROZEN);

        List<AuditEvent> frozenAudits = auditRepository.findAll().stream()
                .filter(e -> "ACCOUNT_FROZEN".equals(e.getAction()) && accountId.toString().equals(e.getTargetId()))
                .toList();
        assertThat(frozenAudits).hasSize(1);

        // Verify nothing for this eventId was sent to the DLT
        String bootstrapServers = TestcontainersConfiguration.getSharedKafka().getBootstrapServers();
        try (KafkaConsumer<String, String> dltConsumer = new KafkaConsumer<>(Map.of(
                ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, bootstrapServers,
                ConsumerConfig.GROUP_ID_CONFIG, "dlt-check-" + UUID.randomUUID(),
                ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest",
                ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class,
                ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class
        ))) {
            dltConsumer.subscribe(Collections.singletonList(KafkaConfig.DECISIONS_DLT_TOPIC));
            ConsumerRecords<String, String> records = dltConsumer.poll(Duration.ofSeconds(2));
            for (ConsumerRecord<String, String> rec : records) {
                assertThat(rec.value()).doesNotContain(eventId.toString());
            }
        }
    }
}
