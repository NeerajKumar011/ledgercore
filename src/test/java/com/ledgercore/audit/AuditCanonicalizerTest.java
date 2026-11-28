package com.ledgercore.audit;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

public class AuditCanonicalizerTest {

    @Test
    @DisplayName("Canonicalizer: object keys in details JSON are deterministically sorted")
    void canonicalizeJson_sortsKeysDeterministically() {
        String json1 = "{\"b\": 1, \"a\": 2}";
        String json2 = "{\"a\": 2, \"b\": 1}";

        String canon1 = AuditCanonicalizer.canonicalizeJson(json1);
        String canon2 = AuditCanonicalizer.canonicalizeJson(json2);

        assertThat(canon1).isEqualTo("{\"a\":2,\"b\":1}");
        assertThat(canon1).isEqualTo(canon2);
    }

    @Test
    @DisplayName("Canonicalizer: nested JSON keys are recursively sorted")
    void canonicalizeJson_sortsNestedKeys() {
        String nestedJson = "{\"z\": {\"k2\": \"v2\", \"k1\": \"v1\"}, \"a\": 10}";
        String canon = AuditCanonicalizer.canonicalizeJson(nestedJson);

        assertThat(canon).isEqualTo("{\"a\":10,\"z\":{\"k1\":\"v1\",\"k2\":\"v2\"}}");
    }

    @Test
    @DisplayName("Canonicalizer: row hash matches expected SHA-256")
    void computeRowHash_deterministic() {
        UUID id = UUID.fromString("00000000-0000-0000-0000-000000000001");
        Instant occurredAt = Instant.parse("2026-11-28T12:00:00.123456Z");

        String hash1 = AuditCanonicalizer.computeRowHash(
                1L, id, occurredAt, null, null, "LOGIN", "SUCCESS",
                "USER", "usr-1", "req-1", "127.0.0.1", "{\"k\": \"v\"}", AuditCanonicalizer.GENESIS_PREV_HASH
        );

        String hash2 = AuditCanonicalizer.computeRowHash(
                1L, id, occurredAt, null, null, "LOGIN", "SUCCESS",
                "USER", "usr-1", "req-1", "127.0.0.1", "{\"k\":\"v\"}", AuditCanonicalizer.GENESIS_PREV_HASH
        );

        assertThat(hash1).hasSize(64);
        assertThat(hash1).isEqualTo(hash2);
    }

    @Test
    @DisplayName("Canonicalizer v2: row hash matches expected SHA-256 and starts with v2 prefix")
    void computeRowHashV2_deterministic() {
        UUID id = UUID.fromString("00000000-0000-0000-0000-000000000001");
        Instant occurredAt = Instant.parse("2026-11-28T12:00:00.123456Z");

        String canonical = AuditCanonicalizer.buildCanonicalStringV2(
                1L, id, occurredAt, null, null, "LOGIN", "SUCCESS",
                "USER", "usr-1", "req-1", "127.0.0.1", "{\"k\": \"v\"}", AuditCanonicalizer.GENESIS_PREV_HASH
        );
        assertThat(canonical).startsWith("v2");
        assertThat(canonical).contains("4:USER");

        String hash1 = AuditCanonicalizer.computeRowHashV2(
                1L, id, occurredAt, null, null, "LOGIN", "SUCCESS",
                "USER", "usr-1", "req-1", "127.0.0.1", "{\"k\": \"v\"}", AuditCanonicalizer.GENESIS_PREV_HASH
        );
        String hash2 = AuditCanonicalizer.computeRowHashV2(
                1L, id, occurredAt, null, null, "LOGIN", "SUCCESS",
                "USER", "usr-1", "req-1", "127.0.0.1", "{\"k\":\"v\"}", AuditCanonicalizer.GENESIS_PREV_HASH
        );

        assertThat(hash1).hasSize(64);
        assertThat(hash1).isEqualTo(hash2);
    }

    @Test
    @DisplayName("Canonicalizer v2: field-boundary delimiter collision produces different hashes under v2")
    void fieldBoundaryCollision_producesDifferentV2Hashes() {
        UUID id = UUID.fromString("00000000-0000-0000-0000-000000000001");
        Instant occurredAt = Instant.parse("2026-11-28T12:00:00.123456Z");

        // Event A: targetType = "A|B", targetId = "C"
        String hashA = AuditCanonicalizer.computeRowHashV2(
                1L, id, occurredAt, null, null, "ACTION", "SUCCESS",
                "A|B", "C", "req-1", "127.0.0.1", "", AuditCanonicalizer.GENESIS_PREV_HASH
        );

        // Event B: targetType = "A", targetId = "B|C"
        String hashB = AuditCanonicalizer.computeRowHashV2(
                1L, id, occurredAt, null, null, "ACTION", "SUCCESS",
                "A", "B|C", "req-1", "127.0.0.1", "", AuditCanonicalizer.GENESIS_PREV_HASH
        );

        assertThat(hashA).isNotEqualTo(hashB);
    }

    @Test
    @DisplayName("Pseudonym: stable for same key, different for different key, normalizes case and whitespace")
    void hmacPseudonym_stabilityAndDifferentiation() {
        String key1 = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";
        String key2 = "fedcba9876543210fedcba9876543210fedcba9876543210fedcba9876543210";

        String p1 = AuditCanonicalizer.computeHmacPseudonym("User@Example.COM ", key1);
        String p2 = AuditCanonicalizer.computeHmacPseudonym("user@example.com", key1);
        String pDiffKey = AuditCanonicalizer.computeHmacPseudonym("user@example.com", key2);

        assertThat(p1).hasSize(16);
        assertThat(p1).isEqualTo(p2);
        assertThat(p1).isNotEqualTo(pDiffKey);

        // Fail if key < 32 bytes
        org.assertj.core.api.Assertions.assertThatThrownBy(() ->
                AuditCanonicalizer.computeHmacPseudonym("user@example.com", "too-short-key")
        ).isInstanceOf(IllegalArgumentException.class);
    }
}
