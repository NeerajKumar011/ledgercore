package com.ledgercore.outbox;

import org.apache.kafka.clients.admin.NewTopic;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.config.TopicBuilder;

@Configuration
public class KafkaConfig {

    public static final String TRANSFERS_TOPIC = "ledgercore.transfers.v1";

    @Bean
    public NewTopic transfersTopic() {
        return TopicBuilder.name(TRANSFERS_TOPIC)
                .partitions(3)
                .replicas(1)
                .build();
    }
}
