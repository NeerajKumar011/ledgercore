package com.ledgercore.audit;

import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.transaction.PlatformTransactionManager;

import java.time.Clock;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class AuditHmacKeyStartupFailureTest {

    private final AuditRepository auditRepository = Mockito.mock(AuditRepository.class);
    private final EntityManager entityManager = Mockito.mock(EntityManager.class);
    private final PlatformTransactionManager txManager = Mockito.mock(PlatformTransactionManager.class);
    private final Clock clock = Clock.systemUTC();

    @Test
    @DisplayName("Startup fail fast: missing or short AUDIT_HMAC_KEY throws IllegalStateException without leaking key")
    void startup_failsOnMissingOrShortHmacKey() {
        MockEnvironment prodEnv = new MockEnvironment();

        assertThatThrownBy(() -> new AuditService(auditRepository, entityManager, clock, txManager, null, prodEnv))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("AUDIT_HMAC_KEY configuration is missing or shorter than 32 bytes");

        String shortKey = "too-short-hmac-key";
        assertThatThrownBy(() -> new AuditService(auditRepository, entityManager, clock, txManager, shortKey, prodEnv))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("AUDIT_HMAC_KEY configuration is missing or shorter than 32 bytes")
                .hasMessageNotContaining(shortKey);
    }

    @Test
    @DisplayName("Startup fail fast: dummy example AUDIT_HMAC_KEY is rejected outside test profile")
    void startup_failsOnDummyHmacKeyOutsideTestProfile() {
        MockEnvironment prodEnv = new MockEnvironment();

        assertThatThrownBy(() -> new AuditService(
                auditRepository, entityManager, clock, txManager, AuditService.DUMMY_AUDIT_HMAC_KEY, prodEnv))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("must not use the dummy example value outside the test profile")
                .hasMessageNotContaining(AuditService.DUMMY_AUDIT_HMAC_KEY);
    }

    @Test
    @DisplayName("Startup succeeds with dummy AUDIT_HMAC_KEY inside test profile or real key outside test profile")
    void startup_succeedsInTestProfileOrWithRealKey() {
        MockEnvironment testEnv = new MockEnvironment().withProperty("spring.profiles.active", "test");
        assertThatCode(() -> new AuditService(
                auditRepository, entityManager, clock, txManager, AuditService.DUMMY_AUDIT_HMAC_KEY, testEnv))
                .doesNotThrowAnyException();

        MockEnvironment prodEnv = new MockEnvironment();
        String realKey = "a1b2c3d4e5f60718293a4b5c6d7e8f90a1b2c3d4e5f60718293a4b5c6d7e8f90";
        assertThatCode(() -> new AuditService(
                auditRepository, entityManager, clock, txManager, realKey, prodEnv))
                .doesNotThrowAnyException();
    }
}
