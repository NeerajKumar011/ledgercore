package com.ledgercore;

import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.testcontainers.kafka.KafkaContainer;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

@TestConfiguration(proxyBeanMethods = false)
public class TestcontainersConfiguration {

	private static final PostgreSQLContainer POSTGRES =
			new PostgreSQLContainer(DockerImageName.parse("postgres:18"));

	private static final KafkaContainer KAFKA =
			new KafkaContainer(DockerImageName.parse("apache/kafka:3.8.0"));

	static {
		POSTGRES.start();
		KAFKA.start();
	}

	@Bean
	@ServiceConnection
	PostgreSQLContainer postgresContainer() {
		// Pin to same major version as docker-compose.yml (postgres:18).
		// Shared singleton across all Spring test contexts avoids starting
		// multiple Docker containers, saving significant total test execution time.
		return POSTGRES;
	}

	@Bean
	@ServiceConnection
	KafkaContainer kafkaContainer() {
		// Pin to same major version as docker-compose.yml (apache/kafka:3.8.0).
		return KAFKA;
	}

	public static KafkaContainer getSharedKafka() {
		return KAFKA;
	}

	public static PostgreSQLContainer getSharedPostgres() {
		return POSTGRES;
	}
}
