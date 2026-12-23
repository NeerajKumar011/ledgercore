package com.ledgercore.auth;

import com.ledgercore.TestcontainersConfiguration;
import com.ledgercore.account.Account;
import com.ledgercore.account.AccountService;
import com.ledgercore.api.AuthTestHelper;
import com.ledgercore.audit.AuditEvent;
import com.ledgercore.audit.AuditRepository;
import com.ledgercore.security.JwtService;
import com.ledgercore.user.Role;
import com.nimbusds.jwt.SignedJWT;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(TestcontainersConfiguration.class)
class JwksAndAnalystIntegrationTest {

    @Value("${local.server.port}")
    private int port;

    @Autowired
    private AuthTestHelper authHelper;

    @Autowired
    private AccountService accountService;

    @Autowired
    private JwtService jwtService;

    @Autowired
    private AuditRepository auditRepository;

    private final ObjectMapper mapper = new ObjectMapper();
    private final HttpClient httpClient = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5))
            .build();

    @Test
    @DisplayName("JWKS endpoint is public, returns stable kid, and exposes zero private fields")
    void jwks_publicAndExposesNoPrivateFields() throws Exception {
        HttpRequest req = HttpRequest.newBuilder()
                .uri(URI.create("http://127.0.0.1:" + port + "/.well-known/jwks.json"))
                .GET()
                .build();
        HttpResponse<String> res = httpClient.send(req, HttpResponse.BodyHandlers.ofString());

        assertThat(res.statusCode()).isEqualTo(200);
        JsonNode root = mapper.readTree(res.body());
        JsonNode keys = root.get("keys");
        assertThat(keys.isArray()).isTrue();
        assertThat(keys.size()).isEqualTo(1);

        JsonNode jwk = keys.get(0);
        assertThat(jwk.get("kty").asString()).isEqualTo("RSA");
        assertThat(jwk.get("alg").asString()).isEqualTo("RS256");
        assertThat(jwk.get("use").asString()).isEqualTo("sig");
        assertThat(jwk.get("kid").asString()).isEqualTo(jwtService.getKeyId());
        assertThat(jwk.hasNonNull("n")).isTrue();
        assertThat(jwk.hasNonNull("e")).isTrue();

        // Must never expose RSA private key fields
        for (String privateField : List.of("d", "p", "q", "dp", "dq", "qi")) {
            assertThat(jwk.has(privateField)).isFalse();
        }

        // Issued token carries matching kid, iss, aud, and <=15m exp
        AuthTestHelper.TestUser user = authHelper.createCustomer("jwks-token");
        SignedJWT parsed = SignedJWT.parse(user.token());
        assertThat(parsed.getHeader().getAlgorithm().getName()).isEqualTo("RS256");
        assertThat(parsed.getHeader().getKeyID()).isEqualTo(jwtService.getKeyId());
        assertThat(parsed.getJWTClaimsSet().getIssuer()).isEqualTo("ledgercore");
        assertThat(parsed.getJWTClaimsSet().getAudience()).containsExactlyInAnyOrder("ledgercore", "sentinelpay");
        long ttlSeconds = (parsed.getJWTClaimsSet().getExpirationTime().getTime()
                - parsed.getJWTClaimsSet().getIssueTime().getTime()) / 1000;
        assertThat(ttlSeconds).isBetween(1L, 900L);
    }

    @Test
    @DisplayName("Admin can change role between CUSTOMER and ANALYST; old tokens die and action is audited")
    void roleChange_betweenCustomerAndAnalyst_revokesOldTokensAndAudits() throws Exception {
        AuthTestHelper.TestUser admin = authHelper.createAdmin("role-admin");
        AuthTestHelper.TestUser target = authHelper.createCustomer("role-target");
        String oldToken = target.token();

        // 1. Non-admin cannot change roles
        HttpResponse<String> custAttempt = putWithAuth(
                "/api/v1/admin/users/" + target.user().getId() + "/role",
                "{\"role\":\"ANALYST\"}",
                oldToken);
        assertThat(custAttempt.statusCode()).isEqualTo(403);

        // 2. Admin promotes CUSTOMER -> ANALYST
        HttpResponse<String> promoteRes = putWithAuth(
                "/api/v1/admin/users/" + target.user().getId() + "/role",
                "{\"role\":\"ANALYST\"}",
                admin.token());
        assertThat(promoteRes.statusCode()).isEqualTo(204);

        // 3. Old token is immediately invalid (token_version incremented)
        HttpResponse<String> oldTokenRes = getWithAuth("/api/v1/accounts", oldToken);
        assertThat(oldTokenRes.statusCode()).isEqualTo(401);

        // 4. Audit log recorded USER_ROLE_CHANGED
        List<AuditEvent> events = auditRepository.findAll();
        assertThat(events).anyMatch(e ->
                "USER_ROLE_CHANGED".equals(e.getAction())
                        && "SUCCESS".equals(e.getOutcome())
                        && target.user().getId().toString().equals(e.getTargetId())
                        && e.getDetails() != null
                        && e.getDetails().contains("ANALYST"));

        // 5. Cannot change a user to ADMIN or change an ADMIN's role
        HttpResponse<String> toAdminRes = putWithAuth(
                "/api/v1/admin/users/" + target.user().getId() + "/role",
                "{\"role\":\"ADMIN\"}",
                admin.token());
        assertThat(toAdminRes.statusCode()).isEqualTo(400);

        HttpResponse<String> fromAdminRes = putWithAuth(
                "/api/v1/admin/users/" + admin.user().getId() + "/role",
                "{\"role\":\"CUSTOMER\"}",
                admin.token());
        assertThat(fromAdminRes.statusCode()).isEqualTo(400);

        // 6. Admin can change ANALYST -> CUSTOMER
        HttpResponse<String> demoteRes = putWithAuth(
                "/api/v1/admin/users/" + target.user().getId() + "/role",
                "{\"role\":\"CUSTOMER\"}",
                admin.token());
        assertThat(demoteRes.statusCode()).isEqualTo(204);
    }

    @Test
    @DisplayName("ANALYST is denied on other users' accounts, deposits, and admin endpoints")
    void analyst_deniedOnOtherAccountsDepositsAndAdminEndpoints() throws Exception {
        AuthTestHelper.TestUser admin = authHelper.createAdmin("analyst-admin");
        AuthTestHelper.TestUser analyst = authHelper.createCustomer("analyst-user");
        AuthTestHelper.TestUser otherCustomer = authHelper.createCustomer("other-cust");
        Account otherAccount = accountService.openAccount(
                otherCustomer.user().getId().toString(), "USD", 0L, otherCustomer.user().getId());
        Account analystAccount = accountService.openAccount(
                analyst.user().getId().toString(), "USD", 0L, analyst.user().getId());

        HttpResponse<String> promoteRes = putWithAuth(
                "/api/v1/admin/users/" + analyst.user().getId() + "/role",
                "{\"role\":\"ANALYST\"}",
                admin.token());
        assertThat(promoteRes.statusCode()).isEqualTo(204);

        // Fresh token after role change (token_version = 1)
        String analystToken = jwtService.generateToken(analyst.user().getId(), Role.ANALYST.name(), 1);

        // Denied on admin endpoints -> 403
        assertThat(getWithAuth("/api/v1/admin/reconciliation", analystToken).statusCode()).isEqualTo(403);
        assertThat(getWithAuth("/api/v1/admin/audit", analystToken).statusCode()).isEqualTo(403);
        assertThat(getWithAuth("/api/v1/admin/outbox/status", analystToken).statusCode()).isEqualTo(403);
        assertThat(putWithAuth(
                "/api/v1/admin/users/" + otherCustomer.user().getId() + "/role",
                "{\"role\":\"ANALYST\"}",
                analystToken).statusCode()).isEqualTo(403);

        // Denied on other user's account -> 404
        assertThat(getWithAuth("/api/v1/accounts/" + otherAccount.getId(), analystToken).statusCode()).isEqualTo(404);

        // Denied on deposits -> 403
        HttpResponse<String> depositRes = postWithAuth(
                "/api/v1/accounts/" + analystAccount.getId() + "/deposits",
                "{\"amountMinor\":1000}",
                analystToken,
                UUID.randomUUID().toString());
        assertThat(depositRes.statusCode()).isEqualTo(403);
    }

    private HttpResponse<String> getWithAuth(String path, String token) throws Exception {
        HttpRequest req = HttpRequest.newBuilder()
                .uri(URI.create("http://127.0.0.1:" + port + path))
                .header("Authorization", "Bearer " + token)
                .GET()
                .build();
        return httpClient.send(req, HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> putWithAuth(String path, String jsonBody, String token) throws Exception {
        HttpRequest req = HttpRequest.newBuilder()
                .uri(URI.create("http://127.0.0.1:" + port + path))
                .header("Authorization", "Bearer " + token)
                .header("Content-Type", "application/json")
                .PUT(HttpRequest.BodyPublishers.ofString(jsonBody))
                .build();
        return httpClient.send(req, HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> postWithAuth(String path, String jsonBody, String token, String idempotencyKey) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder()
                .uri(URI.create("http://127.0.0.1:" + port + path))
                .header("Authorization", "Bearer " + token)
                .header("Content-Type", "application/json");
        if (idempotencyKey != null) {
            b.header("Idempotency-Key", idempotencyKey);
        }
        return httpClient.send(b.POST(HttpRequest.BodyPublishers.ofString(jsonBody)).build(),
                HttpResponse.BodyHandlers.ofString());
    }
}
