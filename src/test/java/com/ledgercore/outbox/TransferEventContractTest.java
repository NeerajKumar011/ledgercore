package com.ledgercore.outbox;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

class TransferEventContractTest {

    private static final Instant FIXED_INSTANT = Instant.parse("2026-11-28T10:15:30.123456789Z");
    private static final Clock FIXED_CLOCK = Clock.fixed(FIXED_INSTANT, ZoneOffset.UTC);

    private final ObjectMapper objectMapper = new ObjectMapper();
    private final TransferEventFactory factory = new TransferEventFactory(objectMapper);

    @Test
    @DisplayName("TRANSFER event matches golden sample JSON (exact fields, types, null handling) and Kafka key")
    void transferEvent_matchesGoldenSampleAndKeyRule() throws Exception {
        UUID eventId = UUID.fromString("11111111-1111-4111-8111-111111111111");
        UUID transferId = UUID.fromString("22222222-2222-4222-8222-222222222222");
        UUID fromAccountId = UUID.fromString("33333333-3333-4333-8333-333333333333");
        UUID toAccountId = UUID.fromString("44444444-4444-4444-8444-444444444444");

        OutboxEvent event = factory.createTransferCompletedEvent(
                eventId,
                transferId,
                "TRANSFER",
                fromAccountId,
                toAccountId,
                10500L,
                "USD",
                FIXED_CLOCK.instant()
        );

        assertThat(event.getPartitionKey()).isEqualTo(fromAccountId.toString());
        assertThat(event.getEventType()).isEqualTo("TransferCompleted");
        assertThat(event.getSchemaVersion()).isEqualTo(1);

        assertMatchesGoldenSample(event.getPayload(), Path.of("docs/samples/transfer-completed-transfer.json"));

        JsonNode actual = objectMapper.readTree(event.getPayload());
        assertThat(actual.get("schemaVersion").isIntegralNumber()).isTrue();
        assertThat(actual.get("amountMinor").isIntegralNumber()).isTrue();
        assertThat(actual.get("fromAccountId").isString()).isTrue();
        assertThat(actual.get("occurredAt").asString()).isEqualTo("2026-11-28T10:15:30.123456Z");
    }

    @Test
    @DisplayName("DEPOSIT event matches golden sample JSON (null fromAccountId, exact fields/types) and Kafka key")
    void depositEvent_matchesGoldenSampleAndKeyRule() throws Exception {
        UUID eventId = UUID.fromString("55555555-5555-4555-8555-555555555555");
        UUID transferId = UUID.fromString("66666666-6666-4666-8666-666666666666");
        UUID systemFundingAccountId = UUID.fromString("99999999-9999-4999-8999-999999999999");
        UUID toAccountId = UUID.fromString("77777777-7777-4777-8777-777777777777");

        OutboxEvent event = factory.createTransferCompletedEvent(
                eventId,
                transferId,
                "DEPOSIT",
                systemFundingAccountId,
                toAccountId,
                50000L,
                "USD",
                FIXED_CLOCK.instant()
        );

        assertThat(event.getPartitionKey()).isEqualTo(toAccountId.toString());
        assertThat(event.getEventType()).isEqualTo("TransferCompleted");
        assertThat(event.getSchemaVersion()).isEqualTo(1);

        assertMatchesGoldenSample(event.getPayload(), Path.of("docs/samples/transfer-completed-deposit.json"));

        JsonNode actual = objectMapper.readTree(event.getPayload());
        assertThat(actual.has("fromAccountId")).isTrue();
        assertThat(actual.get("fromAccountId").isNull()).isTrue();
        assertThat(actual.get("schemaVersion").isIntegralNumber()).isTrue();
        assertThat(actual.get("amountMinor").isIntegralNumber()).isTrue();
        assertThat(actual.get("occurredAt").asString()).isEqualTo("2026-11-28T10:15:30.123456Z");
    }

    private void assertMatchesGoldenSample(String actualPayloadJson, Path samplePath) throws Exception {
        String expectedJson = Files.readString(samplePath);
        JsonNode expected = objectMapper.readTree(expectedJson);
        JsonNode actual = objectMapper.readTree(actualPayloadJson);

        Set<String> expectedKeys = expected.properties().stream()
                .map(java.util.Map.Entry::getKey)
                .collect(Collectors.toSet());
        Set<String> actualKeys = actual.properties().stream()
                .map(java.util.Map.Entry::getKey)
                .collect(Collectors.toSet());

        assertThat(actualKeys).containsExactlyInAnyOrderElementsOf(expectedKeys);
        assertThat(actual).isEqualTo(expected);
    }
}
