package com.ledgercore.security;

import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.JWSSigner;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.jwk.KeyUse;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyFactory;
import java.security.interfaces.RSAPrivateKey;
import java.security.interfaces.RSAPublicKey;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.X509EncodedKeySpec;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.Date;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * Service for issuing asymmetric RS256 JSON Web Tokens and exposing the corresponding public JWK.
 */
@Service
public class JwtService {

    public static final String ISSUER = "ledgercore";
    public static final List<String> AUDIENCES = List.of("ledgercore", "sentinelpay");
    public static final String CLAIM_ROLE = "role";
    public static final String CLAIM_TOKEN_VERSION = "ver";
    public static final int MIN_RSA_KEY_BITS = 2048;
    public static final Duration MAX_ACCESS_TOKEN_EXPIRATION = Duration.ofMinutes(15);

    private final RSAPrivateKey privateKey;
    private final RSAPublicKey publicKey;
    private final String keyId;
    private final RSAKey publicJwk;
    private final Duration tokenExpiration;
    private final Clock clock;

    @Autowired
    public JwtService(
            @Value("${JWT_PRIVATE_KEY_PATH:${ledgercore.jwt.private-key-path:}}") String privateKeyPath,
            @Value("${JWT_PUBLIC_KEY_PATH:${ledgercore.jwt.public-key-path:}}") String publicKeyPath,
            @Value("${ledgercore.jwt.expiration:15m}") Duration tokenExpiration,
            Clock clock) {
        this(
                loadPrivateKey(privateKeyPath),
                loadPublicKey(publicKeyPath),
                tokenExpiration,
                clock
        );
    }

    public JwtService(
            RSAPrivateKey privateKey,
            RSAPublicKey publicKey,
            Duration tokenExpiration,
            Clock clock) {
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
        this.tokenExpiration = Objects.requireNonNull(tokenExpiration, "tokenExpiration must not be null");
        if (tokenExpiration.isZero() || tokenExpiration.isNegative()
                || tokenExpiration.compareTo(MAX_ACCESS_TOKEN_EXPIRATION) > 0) {
            throw new IllegalStateException("Access token expiration must be positive and at most 15 minutes");
        }

        if (privateKey == null || publicKey == null) {
            throw new IllegalStateException("JWT RSA private and public keys must be configured");
        }
        if (privateKey.getModulus().bitLength() < MIN_RSA_KEY_BITS
                || publicKey.getModulus().bitLength() < MIN_RSA_KEY_BITS) {
            throw new IllegalStateException("JWT RSA keys must be at least " + MIN_RSA_KEY_BITS + " bits");
        }

        this.privateKey = privateKey;
        this.publicKey = publicKey;
        try {
            RSAKey thumbprintKey = new RSAKey.Builder(publicKey)
                    .keyUse(KeyUse.SIGNATURE)
                    .algorithm(JWSAlgorithm.RS256)
                    .keyIDFromThumbprint()
                    .build();
            this.keyId = thumbprintKey.getKeyID();
            this.publicJwk = thumbprintKey;
        } catch (Exception e) {
            throw new IllegalStateException("Failed to compute JWK key ID from public key", e);
        }
    }

    public String generateToken(UUID userId, String role, int tokenVersion) {
        Objects.requireNonNull(userId, "userId must not be null");
        Objects.requireNonNull(role, "role must not be null");

        Instant now = clock.instant();
        Instant exp = now.plus(tokenExpiration);

        JWTClaimsSet claimsSet = new JWTClaimsSet.Builder()
                .issuer(ISSUER)
                .audience(AUDIENCES)
                .subject(userId.toString())
                .issueTime(Date.from(now))
                .expirationTime(Date.from(exp))
                .claim(CLAIM_ROLE, role)
                .claim(CLAIM_TOKEN_VERSION, tokenVersion)
                .jwtID(UUID.randomUUID().toString())
                .build();

        JWSHeader header = new JWSHeader.Builder(JWSAlgorithm.RS256)
                .keyID(keyId)
                .build();

        SignedJWT signedJWT = new SignedJWT(header, claimsSet);
        try {
            JWSSigner signer = new RSASSASigner(privateKey);
            signedJWT.sign(signer);
            return signedJWT.serialize();
        } catch (Exception e) {
            throw new IllegalStateException("Failed to sign JWT token", e);
        }
    }

    public String generateToken(UUID userId, String role) {
        return generateToken(userId, role, 0);
    }

    public Duration getTokenExpiration() {
        return tokenExpiration;
    }

    public RSAPublicKey getPublicKey() {
        return publicKey;
    }

    public String getKeyId() {
        return keyId;
    }

    public RSAKey getPublicJwk() {
        return publicJwk;
    }

    private static RSAPrivateKey loadPrivateKey(String pathValue) {
        if (pathValue == null || pathValue.isBlank()) {
            throw new IllegalStateException("JWT_PRIVATE_KEY_PATH must be configured");
        }
        Path path = Path.of(pathValue.trim());
        if (!Files.isReadable(path)) {
            throw new IllegalStateException("JWT private key file is missing or unreadable: " + path);
        }
        try {
            String pem = Files.readString(path, StandardCharsets.US_ASCII);
            byte[] der = parsePem(pem, "PRIVATE KEY");
            PKCS8EncodedKeySpec spec = new PKCS8EncodedKeySpec(der);
            return (RSAPrivateKey) KeyFactory.getInstance("RSA").generatePrivate(spec);
        } catch (IllegalStateException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalStateException("Failed to load RSA private key from " + path, e);
        }
    }

    private static RSAPublicKey loadPublicKey(String pathValue) {
        if (pathValue == null || pathValue.isBlank()) {
            throw new IllegalStateException("JWT_PUBLIC_KEY_PATH must be configured");
        }
        Path path = Path.of(pathValue.trim());
        if (!Files.isReadable(path)) {
            throw new IllegalStateException("JWT public key file is missing or unreadable: " + path);
        }
        try {
            String pem = Files.readString(path, StandardCharsets.US_ASCII);
            byte[] der = parsePem(pem, "PUBLIC KEY");
            X509EncodedKeySpec spec = new X509EncodedKeySpec(der);
            return (RSAPublicKey) KeyFactory.getInstance("RSA").generatePublic(spec);
        } catch (IllegalStateException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalStateException("Failed to load RSA public key from " + path, e);
        }
    }

    private static byte[] parsePem(String pem, String expectedType) {
        String beginMarker = "-----BEGIN " + expectedType + "-----";
        String endMarker = "-----END " + expectedType + "-----";
        int start = pem.indexOf(beginMarker);
        int end = pem.indexOf(endMarker);
        if (start < 0 || end <= start) {
            throw new IllegalStateException("Invalid PEM format: expected " + expectedType);
        }
        String base64 = pem.substring(start + beginMarker.length(), end)
                .replaceAll("\\s+", "");
        return Base64.getDecoder().decode(base64);
    }
}
