package com.ledgercore.auth;

import com.ledgercore.security.JwtService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.interfaces.RSAPrivateKey;
import java.security.interfaces.RSAPublicKey;
import java.time.Clock;
import java.time.Duration;
import java.util.Base64;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class JwtSecretStartupFailureTest {

    @TempDir
    Path tempDir;

    @Test
    @DisplayName("Startup fail fast: missing or blank key paths throw IllegalStateException")
    void startup_failsOnMissingKeyPaths() {
        assertThatThrownBy(() -> new JwtService((String) null, null, Duration.ofMinutes(15), Clock.systemUTC()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("JWT_PRIVATE_KEY_PATH must be configured");

        assertThatThrownBy(() -> new JwtService("   ", "   ", Duration.ofMinutes(15), Clock.systemUTC()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("JWT_PRIVATE_KEY_PATH must be configured");
    }

    @Test
    @DisplayName("Startup fail fast: missing or unreadable PEM files throw IllegalStateException")
    void startup_failsOnMissingPemFiles() throws Exception {
        Path missingPriv = tempDir.resolve("missing-private.pem");
        Path missingPub = tempDir.resolve("missing-public.pem");

        assertThatThrownBy(() -> new JwtService(
                missingPriv.toString(), missingPub.toString(), Duration.ofMinutes(15), Clock.systemUTC()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("missing or unreadable");
    }

    @Test
    @DisplayName("Startup fail fast: RSA key under 2048 bits throws IllegalStateException")
    void startup_failsOnShortRsaKey() throws Exception {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(1024);
        KeyPair pair = generator.generateKeyPair();

        Path privPath = tempDir.resolve("short-private.pem");
        Path pubPath = tempDir.resolve("short-public.pem");
        Files.writeString(privPath, toPem("PRIVATE KEY", pair.getPrivate().getEncoded()), StandardCharsets.US_ASCII);
        Files.writeString(pubPath, toPem("PUBLIC KEY", pair.getPublic().getEncoded()), StandardCharsets.US_ASCII);

        assertThatThrownBy(() -> new JwtService(
                privPath.toString(), pubPath.toString(), Duration.ofMinutes(15), Clock.systemUTC()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("at least 2048 bits");
    }

    @Test
    @DisplayName("Startup fail fast: access token expiration > 15m is rejected; valid 2048-bit keys succeed")
    void startup_failsOnExcessiveExpiration_succeedsWith2048BitKeys() throws Exception {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        KeyPair pair = generator.generateKeyPair();

        assertThatThrownBy(() -> new JwtService(
                (RSAPrivateKey) pair.getPrivate(),
                (RSAPublicKey) pair.getPublic(),
                Duration.ofMinutes(16),
                Clock.systemUTC()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("at most 15 minutes");

        assertThatCode(() -> new JwtService(
                (RSAPrivateKey) pair.getPrivate(),
                (RSAPublicKey) pair.getPublic(),
                Duration.ofMinutes(15),
                Clock.systemUTC()))
                .doesNotThrowAnyException();
    }

    private static String toPem(String type, byte[] encoded) {
        String base64 = Base64.getMimeEncoder(64, new byte[]{'\n'}).encodeToString(encoded);
        return "-----BEGIN " + type + "-----\n" + base64 + "\n-----END " + type + "-----\n";
    }
}
