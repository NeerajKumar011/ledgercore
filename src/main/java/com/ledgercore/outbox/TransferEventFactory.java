package com.ledgercore.outbox;

import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.UUID;

/**
 * Factory creating canonical TransferCompleted v1 domain events and OutboxEvent entities.
 * Strictly excludes PII (no emails, no IPs, no secrets).
 */
@Component
public class TransferEventFactory {

    public static final String AGGREGATE_TYPE_TRANSFER = "TRANSFER";
    public static final String EVENT_TYPE_TRANSFER_COMPLETED = "TransferCompleted";
    public static final int SCHEMA_VERSION_V1 = 1;

    private static final DateTimeFormatter UTC_MICROS_FORMATTER =
            DateTimeFormatter.ofPattern("uuuu-MM-dd'T'HH:mm:ss.SSSSSS'Z'").withZone(ZoneOffset.UTC);

    private final ObjectMapper objectMapper;

    public TransferEventFactory(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper != null ? objectMapper : new ObjectMapper();
    }

    public TransferEventFactory() {
        this(new ObjectMapper());
    }

    public record TransferCompletedPayload(
            UUID eventId,
            int schemaVersion,
            String eventType,
            String occurredAt,
            UUID transferId,
            String kind,
            UUID fromAccountId,
            UUID toAccountId,
            long amountMinor,
            String currency
    ) {}

    public OutboxEvent createTransferCompletedEvent(
            UUID transferId,
            String kind,
            UUID fromAccountId,
            UUID toAccountId,
            long amountMinor,
            String currency,
            Instant occurredAt) {
        return createTransferCompletedEvent(
                UUID.randomUUID(),
                transferId,
                kind,
                fromAccountId,
                toAccountId,
                amountMinor,
                currency,
                occurredAt
        );
    }

    public OutboxEvent createTransferCompletedEvent(
            UUID eventId,
            UUID transferId,
            String kind,
            UUID fromAccountId,
            UUID toAccountId,
            long amountMinor,
            String currency,
            Instant occurredAt) {

        Instant eventOccurredAt = occurredAt != null ? occurredAt : Instant.now();
        String formattedOccurredAt = formatOccurredAt(eventOccurredAt);

        // fromAccountId is null for SYSTEM source (e.g. DEPOSIT)
        UUID effectiveFromAccountId = "DEPOSIT".equalsIgnoreCase(kind) ? null : fromAccountId;

        // partition_key = fromAccountId for TRANSFER, toAccountId for DEPOSIT
        String partitionKey = "DEPOSIT".equalsIgnoreCase(kind)
                ? toAccountId.toString()
                : (fromAccountId != null ? fromAccountId.toString() : toAccountId.toString());

        TransferCompletedPayload payloadRecord = new TransferCompletedPayload(
                eventId,
                SCHEMA_VERSION_V1,
                EVENT_TYPE_TRANSFER_COMPLETED,
                formattedOccurredAt,
                transferId,
                kind,
                effectiveFromAccountId,
                toAccountId,
                amountMinor,
                currency
        );

        String payloadJson;
        try {
            payloadJson = objectMapper.writeValueAsString(payloadRecord);
        } catch (Exception e) {
            throw new IllegalStateException("Failed to serialize TransferCompleted event payload", e);
        }

        Instant createdAt = Instant.now();
        return new OutboxEvent(
                eventId,
                AGGREGATE_TYPE_TRANSFER,
                transferId,
                EVENT_TYPE_TRANSFER_COMPLETED,
                SCHEMA_VERSION_V1,
                partitionKey,
                payloadJson,
                eventOccurredAt,
                createdAt
        );
    }

    public static String formatOccurredAt(Instant occurredAt) {
        Instant instant = occurredAt != null ? occurredAt : Instant.now();
        return UTC_MICROS_FORMATTER.format(instant.truncatedTo(ChronoUnit.MICROS));
    }
}
