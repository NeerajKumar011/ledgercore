package com.ledgercore;

import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.test.context.DynamicPropertyRegistrar;
import org.testcontainers.kafka.KafkaContainer;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.SecureRandom;
import java.security.interfaces.RSAPrivateKey;
import java.security.interfaces.RSAPublicKey;
import java.util.Base64;
import java.util.HexFormat;

@TestConfiguration(proxyBeanMethods = false)
public class TestcontainersConfiguration {

	private static final PostgreSQLContainer POSTGRES =
			new PostgreSQLContainer(DockerImageName.parse("postgres:18"));

	private static final KafkaContainer KAFKA =
			new KafkaContainer(DockerImageName.parse("apache/kafka:3.8.0"));

	private static final RSAPrivateKey TEST_JWT_PRIVATE_KEY;
	private static final RSAPublicKey TEST_JWT_PUBLIC_KEY;

	static {
		try {
			KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
			generator.initialize(2048);
			KeyPair keyPair = generator.generateKeyPair();
			TEST_JWT_PRIVATE_KEY = (RSAPrivateKey) keyPair.getPrivate();
			TEST_JWT_PUBLIC_KEY = (RSAPublicKey) keyPair.getPublic();

			Path tempDir = Files.createTempDirectory("ledgercore-jwt-test-");
			Path privPath = tempDir.resolve("jwt-private.pem");
			Path pubPath = tempDir.resolve("jwt-public.pem");
			Files.writeString(privPath, toPem("PRIVATE KEY", TEST_JWT_PRIVATE_KEY.getEncoded()), StandardCharsets.US_ASCII);
			Files.writeString(pubPath, toPem("PUBLIC KEY", TEST_JWT_PUBLIC_KEY.getEncoded()), StandardCharsets.US_ASCII);
			privPath.toFile().deleteOnExit();
			pubPath.toFile().deleteOnExit();
			tempDir.toFile().deleteOnExit();

			System.setProperty("ledgercore.jwt.private-key-path", privPath.toAbsolutePath().toString());
			System.setProperty("ledgercore.jwt.public-key-path", pubPath.toAbsolutePath().toString());

			byte[] hmacBytes = new byte[32];
			new SecureRandom().nextBytes(hmacBytes);
			System.setProperty("ledgercore.audit.hmac-key", HexFormat.of().formatHex(hmacBytes));

			System.setProperty("spring.kafka.producer.properties.request.timeout.ms", "1000");
			System.setProperty("spring.kafka.producer.properties.delivery.timeout.ms", "2000");
			System.setProperty("spring.lifecycle.timeout-per-shutdown-phase", "2s");
			System.setProperty("spring.task.scheduling.shutdown.await-termination", "true");
			System.setProperty("spring.task.scheduling.shutdown.await-termination-period", "2s");
			System.setProperty("spring.test.context.cache.maxSize", "4");
		} catch (Exception e) {
			throw new IllegalStateException("Failed to initialize temporary test RSA keys", e);
		}
		POSTGRES.start();
		KAFKA.start();
	}

	private static String toPem(String type, byte[] encoded) {
		String base64 = Base64.getMimeEncoder(64, new byte[]{'\n'}).encodeToString(encoded);
		return "-----BEGIN " + type + "-----\n" + base64 + "\n-----END " + type + "-----\n";
	}

	public static RSAPrivateKey getTestJwtPrivateKey() {
		return TEST_JWT_PRIVATE_KEY;
	}

	public static RSAPublicKey getTestJwtPublicKey() {
		return TEST_JWT_PUBLIC_KEY;
	}

	@Bean
	DynamicPropertyRegistrar testcontainersProperties() {
		// Supply datasource and Kafka properties via DynamicPropertyRegistrar instead of
		// @ServiceConnection container beans, so Spring context close/eviction never stops
		// the shared static containers; only Testcontainers Ryuk stops them on JVM exit.
		return registry -> {
			registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
			registry.add("spring.datasource.username", POSTGRES::getUsername);
			registry.add("spring.datasource.password", POSTGRES::getPassword);
			registry.add("spring.kafka.bootstrap-servers", KAFKA::getBootstrapServers);
		};
	}

	public static KafkaContainer getSharedKafka() {
		return KAFKA;
	}

	public static PostgreSQLContainer getSharedPostgres() {
		return POSTGRES;
	}
}
