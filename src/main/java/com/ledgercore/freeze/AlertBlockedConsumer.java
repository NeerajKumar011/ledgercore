package com.ledgercore.freeze;

import com.ledgercore.account.Account;
import com.ledgercore.account.AccountKind;
import com.ledgercore.account.AccountRepository;
import com.ledgercore.account.AccountStatus;
import com.ledgercore.audit.AuditService;
import com.ledgercore.outbox.KafkaConfig;
import com.ledgercore.transfer.AccountNotFoundException;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.time.Clock;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/**
 * Consumes AlertBlocked decisions from SentinelPay and freezes active CUSTOMER accounts.
 */
@Component
public class AlertBlockedConsumer {

    private static final Logger log = LoggerFactory.getLogger(AlertBlockedConsumer.class);
    private static final int SUPPORTED_SCHEMA_VERSION = 1;
    private static final String EXPECTED_EVENT_TYPE = "AlertBlocked";

    private final ObjectMapper objectMapper;
    private final AccountRepository accountRepository;
    private final ProcessedDecisionEventRepository processedEventRepository;
    private final AuditService auditService;
    private final TransactionTemplate transactionTemplate;
    private final Clock clock;
    private final MeterRegistry meterRegistry;

    public AlertBlockedConsumer(
            ObjectMapper objectMapper,
            AccountRepository accountRepository,
            ProcessedDecisionEventRepository processedEventRepository,
            AuditService auditService,
            TransactionTemplate transactionTemplate,
            Clock clock,
            MeterRegistry meterRegistry) {
        this.objectMapper = objectMapper;
        this.accountRepository = accountRepository;
        this.processedEventRepository = processedEventRepository;
        this.auditService = auditService;
        this.transactionTemplate = transactionTemplate;
        this.clock = clock;
        this.meterRegistry = meterRegistry;
    }

    @KafkaListener(
            topics = KafkaConfig.DECISIONS_TOPIC,
            groupId = KafkaConfig.FREEZE_CONSUMER_GROUP,
            containerFactory = "freezeKafkaListenerContainerFactory",
            autoStartup = "${ledgercore.freeze.enabled:true}"
    )
    public void onMessage(String payload) {
        ParsedDecision decision = parseAndValidate(payload);

        transactionTemplate.executeWithoutResult(status -> {
            // 1. Acquire account row lock first (all row locks before audit advisory lock)
            Account account = accountRepository.findByIdForUpdate(decision.accountId())
                    .orElseThrow(() -> new AccountNotFoundException(decision.accountId()));

            // 2. Idempotency check in the same transaction
            boolean firstTime = processedEventRepository.insertIfAbsent(
                    decision.eventId(),
                    decision.alertId(),
                    decision.accountId(),
                    decision.eventType(),
                    clock.instant()
            );
            if (!firstTime) {
                log.info("Duplicate AlertBlocked event {} for account {} ignored",
                        decision.eventId(), decision.accountId());
                meterRegistry.counter("ledgercore.decisions.consumed.total", "event_type", decision.eventType(), "outcome", "duplicate").increment();
                return;
            }

            // 3. Freeze only CUSTOMER + ACTIVE accounts; SYSTEM / FROZEN / CLOSED are logged no-ops
            if (account.getKind() != AccountKind.CUSTOMER || account.getStatus() != AccountStatus.ACTIVE) {
                log.info("AlertBlocked event {} is a no-op for account {} (kind={}, status={})",
                        decision.eventId(), account.getId(), account.getKind(), account.getStatus());
                meterRegistry.counter("ledgercore.decisions.consumed.total", "event_type", decision.eventType(), "outcome", "noop").increment();
                return;
            }

            account.freeze();
            accountRepository.save(account);
            meterRegistry.counter("ledgercore.decisions.consumed.total", "event_type", decision.eventType(), "outcome", "frozen").increment();
            meterRegistry.counter("ledgercore.freezes.total", "source", "decision").increment();

            // 4. Record audit event in the same transaction (audit advisory lock last)
            UUID actorUserId = parseUuidOrNull(decision.decidedBy());
            String actorRole = sanitizeRole(decision.decidedByRole());
            String detailsJson = buildDetailsJson(decision);

            auditService.recordAdmin(
                    "ACCOUNT_FROZEN",
                    "SUCCESS",
                    actorUserId,
                    actorRole,
                    "ACCOUNT",
                    account.getId().toString(),
                    detailsJson
            );
        });
    }

    private ParsedDecision parseAndValidate(String payload) {
        if (payload == null || payload.isBlank()) {
            throw new NonRetryableDecisionException("Empty AlertBlocked payload");
        }
        final JsonNode root;
        try {
            root = objectMapper.readTree(payload);
        } catch (Exception e) {
            throw new NonRetryableDecisionException("Malformed JSON in AlertBlocked payload", e);
        }
        if (root == null || !root.isObject()) {
            throw new NonRetryableDecisionException("AlertBlocked payload must be a JSON object");
        }

        JsonNode versionNode = root.get("schemaVersion");
        if (versionNode == null || !versionNode.isIntegralNumber() || versionNode.asInt() != SUPPORTED_SCHEMA_VERSION) {
            throw new NonRetryableDecisionException("Unsupported schemaVersion: " + versionNode);
        }

        JsonNode eventTypeNode = root.get("eventType");
        if (eventTypeNode == null || !eventTypeNode.isString() || !EXPECTED_EVENT_TYPE.equals(eventTypeNode.asString())) {
            throw new NonRetryableDecisionException("Unexpected eventType: " + eventTypeNode);
        }

        UUID eventId = requireUuid(root, "eventId");
        UUID alertId = requireUuid(root, "alertId");
        UUID transferId = requireUuid(root, "transferId");
        UUID accountId = requireUuid(root, "accountId");

        JsonNode decidedByNode = root.get("decidedBy");
        String decidedBy = (decidedByNode != null && decidedByNode.isString() && !decidedByNode.asString().isBlank())
                ? decidedByNode.asString()
                : null;

        JsonNode roleNode = root.get("decidedByRole");
        String decidedByRole = (roleNode != null && roleNode.isString() && !roleNode.asString().isBlank())
                ? roleNode.asString()
                : null;

        return new ParsedDecision(eventId, EXPECTED_EVENT_TYPE, alertId, transferId, accountId, decidedBy, decidedByRole);
    }

    private static UUID requireUuid(JsonNode root, String field) {
        JsonNode node = root.get(field);
        if (node == null || !node.isString() || node.asString().isBlank()) {
            throw new NonRetryableDecisionException("Missing or invalid UUID field: " + field);
        }
        try {
            return UUID.fromString(node.asString().trim());
        } catch (IllegalArgumentException e) {
            throw new NonRetryableDecisionException("Invalid UUID for field " + field + ": " + node.asString(), e);
        }
    }

    private static UUID parseUuidOrNull(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return UUID.fromString(value.trim());
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private static String sanitizeRole(String role) {
        if (role == null || role.isBlank()) {
            return null;
        }
        String trimmed = role.trim();
        return trimmed.length() <= 10 ? trimmed : trimmed.substring(0, 10);
    }

    private String buildDetailsJson(ParsedDecision decision) {
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("alertId", decision.alertId().toString());
        details.put("eventId", decision.eventId().toString());
        details.put("decidedBy", decision.decidedBy());
        try {
            return objectMapper.writeValueAsString(details);
        } catch (Exception e) {
            throw new IllegalStateException("Failed to serialize ACCOUNT_FROZEN audit details", e);
        }
    }

    private record ParsedDecision(
            UUID eventId,
            String eventType,
            UUID alertId,
            UUID transferId,
            UUID accountId,
            String decidedBy,
            String decidedByRole
    ) {}
}
