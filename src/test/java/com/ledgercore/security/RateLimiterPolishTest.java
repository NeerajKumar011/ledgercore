package com.ledgercore.security;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

public class RateLimiterPolishTest {

    @Test
    @DisplayName("Task 8: Path percent decoder decodes %XX sequences without converting + to space")
    public void testDecodePathPercentPreservesPlus() {
        // Percent-encoded letters
        assertThat(RateLimitingFilter.decodePathPercent("/api/v1/auth/log%69n"))
                .isEqualTo("/api/v1/auth/login");

        // Literal plus sign must NOT be converted to space
        assertThat(RateLimitingFilter.decodePathPercent("/api/v1/auth/login+test"))
                .isEqualTo("/api/v1/auth/login+test");

        // Percent-encoded plus (%2B)
        assertThat(RateLimitingFilter.decodePathPercent("/api/v1/auth/login%2Btest"))
                .isEqualTo("/api/v1/auth/login+test");

        // Percent-encoded space (%20)
        assertThat(RateLimitingFilter.decodePathPercent("/api/v1/auth/login%20test"))
                .isEqualTo("/api/v1/auth/login test");

        // Mixed sequence with multi-byte UTF-8 (%C3%A9 = é)
        assertThat(RateLimitingFilter.decodePathPercent("/api/v1/test/%C3%A9+plus"))
                .isEqualTo("/api/v1/test/é+plus");
    }

    @Test
    @DisplayName("Task 8: RateLimiter evicts oldest 10% batch in one pass when reaching capacity")
    public void testEvictOldestBatch() {
        RateLimitingFilter filter = new RateLimitingFilter(10, 5, 20, new tools.jackson.databind.ObjectMapper(), java.time.Clock.systemUTC());
        filter.setMaxTrackedEntries(20);

        // Put 20 entries with distinct timestamps
        for (int i = 0; i < 20; i++) {
            filter.putWindow("key_" + i, new RateLimitingFilter.Window(1000L + i, 1));
        }
        assertThat(filter.getTrackedEntriesCount()).isEqualTo(20);

        // Evict when at capacity: should drop oldest 10% = 2 entries (key_0 and key_1)
        filter.evictOldest();
        assertThat(filter.getTrackedEntriesCount()).isEqualTo(18);

        // Verify the two oldest (key_0 and key_1) were removed
        assertThat(filter.getWindow("key_0")).isNull();
        assertThat(filter.getWindow("key_1")).isNull();

        // Newer entries remain
        assertThat(filter.getWindow("key_2")).isNotNull();
        assertThat(filter.getWindow("key_19")).isNotNull();
    }
}
