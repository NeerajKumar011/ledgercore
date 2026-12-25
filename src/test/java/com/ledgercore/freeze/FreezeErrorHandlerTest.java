package com.ledgercore.freeze;

import com.ledgercore.outbox.KafkaConfig;
import com.ledgercore.transfer.AccountNotFoundException;
import org.hibernate.exception.JDBCConnectionException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.kafka.listener.ListenerExecutionFailedException;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.util.backoff.BackOff;
import org.springframework.util.backoff.ExponentialBackOff;
import org.springframework.util.backoff.FixedBackOff;

import java.sql.SQLException;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

class FreezeErrorHandlerTest {

    @Test
    @DisplayName("Transient DB exceptions (including wrapped) use infinite ExponentialBackOff capped at 30s")
    void transientDbExceptions_useUnlimitedExponentialBackOff() {
        Throwable[] transientCases = new Throwable[]{
                new CannotAcquireLockException("lock timeout"),
                new QueryTimeoutException("query timeout"),
                new CannotCreateTransactionException("pool down", new SQLException("conn refused", "08001")),
                new ListenerExecutionFailedException("wrapped",
                        new JDBCConnectionException("conn reset", new SQLException("reset", "08006"))),
                new ListenerExecutionFailedException("wrapped",
                        new RuntimeException("nested", new SQLException("lock", "55P03")))
        };

        for (Throwable ex : transientCases) {
            assertThat(KafkaConfig.isTransientDatabaseException(ex)).isTrue();
            BackOff backOff = KafkaConfig.resolveFreezeBackOff(ex, 500L);
            assertThat(backOff).isInstanceOf(ExponentialBackOff.class);
            ExponentialBackOff exp = (ExponentialBackOff) backOff;
            assertThat(exp.getMaxInterval()).isEqualTo(30_000L);
            assertThat(exp.getMaxElapsedTime()).isEqualTo(Long.MAX_VALUE);
            assertThat(exp.getMaxAttempts()).isEqualTo(Long.MAX_VALUE);
        }
    }

    @Test
    @DisplayName("Non-retryable decision errors skip retries and route straight to DLT")
    void nonRetryableDecisionErrors_zeroRetries() {
        Throwable[] nonRetryable = new Throwable[]{
                new NonRetryableDecisionException("bad json"),
                new ListenerExecutionFailedException("wrapped", new AccountNotFoundException(UUID.randomUUID()))
        };

        for (Throwable ex : nonRetryable) {
            assertThat(KafkaConfig.isNonRetryableDecisionFailure(ex)).isTrue();
            BackOff backOff = KafkaConfig.resolveFreezeBackOff(ex, 500L);
            assertThat(backOff).isInstanceOf(FixedBackOff.class);
            assertThat(((FixedBackOff) backOff).getMaxAttempts()).isZero();
        }
    }

    @Test
    @DisplayName("Other unexpected errors get limited retries before DLT")
    void unexpectedErrors_limitedRetriesThenDlt() {
        BackOff backOff = KafkaConfig.resolveFreezeBackOff(new IllegalStateException("unexpected bug"), 500L);
        assertThat(backOff).isInstanceOf(FixedBackOff.class);
        assertThat(((FixedBackOff) backOff).getMaxAttempts()).isEqualTo(3L);
    }
}
