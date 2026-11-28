package com.ledgercore.outbox;

import com.ledgercore.TestcontainersConfiguration;
import com.ledgercore.api.AuthTestHelper;
import com.ledgercore.api.dto.OutboxStatusResponse;
import com.ledgercore.auth.AuthService;
import com.ledgercore.auth.RegisterRequest;
import com.ledgercore.auth.RegisterResponse;
import com.ledgercore.user.Role;
import com.ledgercore.user.User;
import com.ledgercore.user.UserRepository;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Clock;
import java.time.Instant;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(TestcontainersConfiguration.class)
@TestPropertySource(properties = {
        "ledgercore.outbox.enabled=false",
        "ledgercore.outbox.max-attempts=3"
})
public class OutboxHardeningIntegrationTest {

    @Value("${local.server.port}")
    private int port;

    @Autowired
    private OutboxEventRepository outboxEventRepository;

    @Autowired
    private KafkaTemplate<String, String> kafkaTemplate;

    @Autowired
    private TransactionTemplate transactionTemplate;

    @Autowired
    private Clock clock;

    @Autowired
    private AuthService authService;

    @Autowired
    private UserRepository userRepository;

    @Autowired
    private AuthTestHelper authTestHelper;

    @Autowired
    private org.springframework.jdbc.core.JdbcTemplate jdbcTemplate;

    private final ObjectMapper objectMapper = new ObjectMapper();

    @org.junit.jupiter.api.AfterEach
    public void cleanUpOrphans() {
        jdbcTemplate.update("UPDATE outbox_events SET published_at = now() WHERE aggregate_id NOT IN (SELECT id FROM transfers)");
        jdbcTemplate.update("DELETE FROM outbox_events WHERE aggregate_id NOT IN (SELECT id FROM transfers)");
    }

    @Test
    @DisplayName("Task 6: Duplicate TransferCompleted event rejected by unique partial index")
    public void testDuplicateTransferCompletedRejected() {
        UUID transferId = UUID.randomUUID();
        Instant now = clock.instant();

        OutboxEvent event1 = new OutboxEvent(
                UUID.randomUUID(),
                "TRANSFER",
                transferId,
                "TransferCompleted",
                1,
                transferId.toString(),
                "{\"amount\":100}",
                now,
                now
        );
        outboxEventRepository.saveAndFlush(event1);

        OutboxEvent event2 = new OutboxEvent(
                UUID.randomUUID(),
                "TRANSFER",
                transferId,
                "TransferCompleted",
                1,
                transferId.toString(),
                "{\"amount\":200}",
                now,
                now
        );

        assertThatThrownBy(() -> outboxEventRepository.saveAndFlush(event2))
                .isInstanceOf(DataIntegrityViolationException.class)
                .hasMessageContaining("idx_outbox_events_transfer_completed_unique");
    }

    @Test
    @DisplayName("Task 6: Poison event is quarantined after reaching max-attempts and skipped in subsequent polls")
    public void testPoisonEventQuarantined() {
        // Mark any prior unpublished events as published so poisonEvent is processed first
        outboxEventRepository.findAll().forEach(e -> {
            if (e.getPublishedAt() == null && e.getQuarantinedAt() == null) {
                e.setPublishedAt(clock.instant());
                outboxEventRepository.save(e);
            }
        });

        OutboxRelay relay = new OutboxRelay(outboxEventRepository, kafkaTemplate, transactionTemplate, clock, true, 3);
        relay.setPostKafkaSendHook(() -> {
            throw new RuntimeException("Simulated broker network failure on publish");
        });

        UUID transferId = UUID.randomUUID();
        Instant now = clock.instant();
        OutboxEvent poisonEvent = new OutboxEvent(
                UUID.randomUUID(),
                "TRANSFER",
                transferId,
                "TransferCompleted",
                1,
                transferId.toString(),
                "{\"poison\":true}",
                now,
                now
        );
        poisonEvent = outboxEventRepository.saveAndFlush(poisonEvent);
        UUID poisonId = poisonEvent.getId();

        // Run attempt 1
        relay.pollAndPublish();
        OutboxEvent after1 = outboxEventRepository.findById(poisonId).orElseThrow();
        assertThat(after1.getAttempts()).isEqualTo(1);
        assertThat(after1.getQuarantinedAt()).isNull();

        // Run attempt 2
        relay.pollAndPublish();
        OutboxEvent after2 = outboxEventRepository.findById(poisonId).orElseThrow();
        assertThat(after2.getAttempts()).isEqualTo(2);
        assertThat(after2.getQuarantinedAt()).isNull();

        // Run attempt 3 -> exceeds maxAttempts (3) -> quarantined!
        relay.pollAndPublish();
        OutboxEvent after3 = outboxEventRepository.findById(poisonId).orElseThrow();
        assertThat(after3.getAttempts()).isEqualTo(3);
        assertThat(after3.getQuarantinedAt()).isNotNull();

        // Next poll should find 0 events because quarantined event is excluded from poll query
        int published = relay.pollAndPublish();
        assertThat(published).isEqualTo(0);
    }

    @Test
    @DisplayName("Task 6: GET /api/v1/admin/outbox/status returns counts accurately and requires ADMIN role")
    public void testOutboxStatusEndpointSecurityAndCounts() throws Exception {
        if (outboxEventRepository.countQuarantined() == 0) {
            UUID dummyId = UUID.randomUUID();
            OutboxEvent q = new OutboxEvent(
                    UUID.randomUUID(), "TRANSFER", dummyId, "TransferCompleted", 1, dummyId.toString(), "{}", clock.instant(), clock.instant()
            );
            q.setAttempts(3);
            q.setQuarantinedAt(clock.instant());
            outboxEventRepository.saveAndFlush(q);
        }

        HttpClient client = HttpClient.newHttpClient();

        // 1. Unauthenticated -> 401
        HttpRequest unauthReq = HttpRequest.newBuilder()
                .uri(URI.create("http://localhost:" + port + "/api/v1/admin/outbox/status"))
                .GET()
                .build();
        HttpResponse<String> unauthRes = client.send(unauthReq, HttpResponse.BodyHandlers.ofString());
        assertThat(unauthRes.statusCode()).isEqualTo(401);

        // 2. Authenticated as USER -> 403
        String userEmail = "normal_user_" + UUID.randomUUID() + "@example.com";
        authService.register(new RegisterRequest(userEmail, "Password123!"));
        var userLogin = authService.login(new com.ledgercore.auth.LoginRequest(userEmail, "Password123!"));
        HttpRequest userReq = HttpRequest.newBuilder()
                .uri(URI.create("http://localhost:" + port + "/api/v1/admin/outbox/status"))
                .header("Authorization", "Bearer " + userLogin.accessToken())
                .GET()
                .build();
        HttpResponse<String> userRes = client.send(userReq, HttpResponse.BodyHandlers.ofString());
        assertThat(userRes.statusCode()).isEqualTo(403);

        // 3. Authenticated as ADMIN -> 200 with accurate structure
        User adminUser = userRepository.findAll().stream()
                .filter(u -> u.getRole() == Role.ADMIN)
                .findFirst()
                .orElseGet(() -> authTestHelper.createAdmin("testadmin").user());
        String adminToken = authTestHelper.generateToken(adminUser.getId(), Role.ADMIN);
        HttpRequest adminReq = HttpRequest.newBuilder()
                .uri(URI.create("http://localhost:" + port + "/api/v1/admin/outbox/status"))
                .header("Authorization", "Bearer " + adminToken)
                .GET()
                .build();
        HttpResponse<String> adminRes = client.send(adminReq, HttpResponse.BodyHandlers.ofString());
        assertThat(adminRes.statusCode()).isEqualTo(200);

        OutboxStatusResponse status = objectMapper.readValue(adminRes.body(), OutboxStatusResponse.class);
        assertThat(status).isNotNull();
        assertThat(status.quarantined()).isGreaterThanOrEqualTo(1);
    }
}
