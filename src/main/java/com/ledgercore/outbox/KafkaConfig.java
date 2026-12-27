package com.ledgercore.outbox;

import com.ledgercore.freeze.NonRetryableDecisionException;
import com.ledgercore.transfer.AccountNotFoundException;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.hibernate.PessimisticLockException;
import org.hibernate.exception.JDBCConnectionException;
import org.hibernate.exception.LockTimeoutException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.TransientDataAccessException;
import org.springframework.kafka.config.ConcurrentKafkaListenerContainerFactory;
import org.springframework.kafka.config.TopicBuilder;
import org.springframework.kafka.core.ConsumerFactory;
import org.springframework.kafka.core.DefaultKafkaConsumerFactory;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.listener.ContainerProperties;
import org.springframework.kafka.listener.DeadLetterPublishingRecoverer;
import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.transaction.TransactionTimedOutException;
import org.springframework.util.backoff.BackOff;
import org.springframework.util.backoff.ExponentialBackOff;
import org.springframework.util.backoff.FixedBackOff;

import java.net.ConnectException;
import java.net.SocketTimeoutException;
import java.sql.SQLException;
import java.sql.SQLTransientException;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.Set;

@Configuration
public class KafkaConfig {

    public static final String TRANSFERS_TOPIC = "ledgercore.transfers.v1";
    public static final String DECISIONS_TOPIC = "sentinelpay.decisions.v1";
    public static final String DECISIONS_DLT_TOPIC = "sentinelpay.decisions.v1.dlt";
    public static final String FREEZE_CONSUMER_GROUP = "ledgercore-freeze";
    public static final long TRANSIENT_RETRY_MAX_INTERVAL_MS = 30_000L;

    @Bean
    public NewTopic transfersTopic() {
        return TopicBuilder.name(TRANSFERS_TOPIC)
                .partitions(3)
                .replicas(1)
                .build();
    }

    @Bean
    public NewTopic decisionsTopic() {
        return TopicBuilder.name(DECISIONS_TOPIC)
                .partitions(3)
                .replicas(1)
                .build();
    }

    @Bean
    public NewTopic decisionsDltTopic() {
        return TopicBuilder.name(DECISIONS_DLT_TOPIC)
                .partitions(3)
                .replicas(1)
                .build();
    }

    @Bean
    public ConsumerFactory<String, String> freezeConsumerFactory(
            KafkaTemplate<String, String> kafkaTemplate,
            @Value("${spring.kafka.bootstrap-servers:localhost:9092}") String fallbackBootstrapServers) {
        Object bootstrapServers = kafkaTemplate.getProducerFactory()
                .getConfigurationProperties()
                .getOrDefault(ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, fallbackBootstrapServers);
        Map<String, Object> props = new HashMap<>();
        props.put(ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, bootstrapServers);
        props.put(ConsumerConfig.GROUP_ID_CONFIG, FREEZE_CONSUMER_GROUP);
        props.put(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class);
        props.put(ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class);
        props.put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest");
        props.put(ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG, false);
        return new DefaultKafkaConsumerFactory<>(props);
    }

    @Bean
    public ConcurrentKafkaListenerContainerFactory<String, String> freezeKafkaListenerContainerFactory(
            ConsumerFactory<String, String> freezeConsumerFactory,
            KafkaTemplate<String, String> kafkaTemplate,
            @Value("${ledgercore.freeze.transient-retry-initial-ms:500}") long transientRetryInitialMs) {
        ConcurrentKafkaListenerContainerFactory<String, String> factory =
                new ConcurrentKafkaListenerContainerFactory<>();
        factory.setConsumerFactory(freezeConsumerFactory);
        factory.getContainerProperties().setAckMode(ContainerProperties.AckMode.RECORD);
        factory.getContainerProperties().setShutdownTimeout(2000L);

        DeadLetterPublishingRecoverer recoverer = new DeadLetterPublishingRecoverer(
                kafkaTemplate,
                (record, ex) -> new TopicPartition(DECISIONS_DLT_TOPIC, record.partition())
        );

        DefaultErrorHandler errorHandler = new DefaultErrorHandler(recoverer, new FixedBackOff(500L, 3L));
        errorHandler.addNotRetryableExceptions(NonRetryableDecisionException.class, AccountNotFoundException.class);
        errorHandler.setBackOffFunction((record, ex) -> resolveFreezeBackOff(ex, transientRetryInitialMs));
        factory.setCommonErrorHandler(errorHandler);

        return factory;
    }

    public static BackOff resolveFreezeBackOff(Throwable ex, long transientInitialMs) {
        if (isNonRetryableDecisionFailure(ex)) {
            return new FixedBackOff(0L, 0L);
        }
        if (isTransientDatabaseException(ex)) {
            ExponentialBackOff backOff = new ExponentialBackOff(Math.max(1L, transientInitialMs), 2.0);
            backOff.setMaxInterval(TRANSIENT_RETRY_MAX_INTERVAL_MS);
            backOff.setMaxElapsedTime(Long.MAX_VALUE);
            backOff.setMaxAttempts(Long.MAX_VALUE);
            return backOff;
        }
        return new FixedBackOff(500L, 3L);
    }

    public static boolean isNonRetryableDecisionFailure(Throwable ex) {
        Set<Throwable> visited = java.util.Collections.newSetFromMap(new IdentityHashMap<>());
        Throwable cur = ex;
        while (cur != null && visited.add(cur)) {
            if (cur instanceof NonRetryableDecisionException || cur instanceof AccountNotFoundException) {
                return true;
            }
            cur = cur.getCause();
        }
        return false;
    }

    public static boolean isTransientDatabaseException(Throwable ex) {
        Set<Throwable> visited = java.util.Collections.newSetFromMap(new IdentityHashMap<>());
        Throwable cur = ex;
        while (cur != null && visited.add(cur)) {
            if (cur instanceof TransientDataAccessException
                    || cur instanceof DataAccessResourceFailureException
                    || cur instanceof CannotCreateTransactionException
                    || cur instanceof TransactionTimedOutException
                    || cur instanceof JDBCConnectionException
                    || cur instanceof LockTimeoutException
                    || cur instanceof PessimisticLockException
                    || cur instanceof SQLTransientException
                    || cur instanceof ConnectException
                    || cur instanceof SocketTimeoutException) {
                return true;
            }
            if (cur instanceof SQLException sqlEx && isTransientSqlState(sqlEx.getSQLState())) {
                return true;
            }
            cur = cur.getCause();
        }
        return false;
    }

    private static boolean isTransientSqlState(String sqlState) {
        if (sqlState == null) {
            return false;
        }
        return sqlState.startsWith("08")
                || "40001".equals(sqlState)
                || "40P01".equals(sqlState)
                || "55P03".equals(sqlState)
                || "57P01".equals(sqlState)
                || "57P02".equals(sqlState)
                || "57P03".equals(sqlState);
    }
}
