package com.ledgercore.observability;

import com.ledgercore.TestcontainersConfiguration;
import com.ledgercore.account.Account;
import com.ledgercore.account.AccountService;
import com.ledgercore.api.AuthTestHelper;
import com.ledgercore.transfer.TransferCommand;
import com.ledgercore.transfer.TransferResult;
import com.ledgercore.transfer.TransferService;
import com.ledgercore.transfer.TransferStatus;
import com.ledgercore.user.Role;
import io.micrometer.core.instrument.MeterRegistry;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.micrometer.metrics.test.autoconfigure.AutoConfigureMetrics;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureMetrics
@Import(TestcontainersConfiguration.class)
class ObservabilityIntegrationTest {

    @LocalServerPort
    private int port;

    @Autowired
    private AuthTestHelper authHelper;

    @Autowired
    private AccountService accountService;

    @Autowired
    private TransferService transferService;

    @Autowired
    private MeterRegistry meterRegistry;

    private final HttpClient httpClient = HttpClient.newHttpClient();

    @Test
    @DisplayName("Actuator health is public; prometheus & metrics require ADMIN; OpenAPI disabled by default")
    void actuatorSecurityAndDefaultOpenApiDisabled() throws Exception {
        // Public health
        HttpResponse<String> health = get("/actuator/health", null);
        assertThat(health.statusCode()).isEqualTo(200);

        // Unauthenticated -> 401
        assertThat(get("/actuator/prometheus", null).statusCode()).isEqualTo(401);
        assertThat(get("/actuator/metrics", null).statusCode()).isEqualTo(401);
        assertThat(get("/v3/api-docs", null).statusCode()).isEqualTo(401);

        // Customer -> 403 on actuator metrics/prometheus
        AuthTestHelper.TestUser customer = authHelper.createCustomer("obs-cust");
        assertThat(get("/actuator/prometheus", customer.token()).statusCode()).isEqualTo(403);
        assertThat(get("/actuator/metrics", customer.token()).statusCode()).isEqualTo(403);

        // Analyst -> 403 on actuator metrics/prometheus
        String analystToken = authHelper.generateToken(customer.id(), Role.ANALYST);
        assertThat(get("/actuator/prometheus", analystToken).statusCode()).isEqualTo(403);

        // Admin -> 200 on actuator prometheus & metrics, 404 on disabled OpenAPI
        AuthTestHelper.TestUser admin = authHelper.createAdmin("obs-admin");
        HttpResponse<String> promRes = get("/actuator/prometheus", admin.token());
        assertThat(promRes.statusCode()).isEqualTo(200);
        assertThat(promRes.body()).contains("jvm_");

        HttpResponse<String> metricsRes = get("/actuator/metrics", admin.token());
        assertThat(metricsRes.statusCode()).isEqualTo(200);

        HttpResponse<String> openApiDisabled = get("/v3/api-docs", admin.token());
        assertThat(openApiDisabled.statusCode()).isEqualTo(404);
    }

    @Test
    @DisplayName("Transfer counters are recorded in MeterRegistry and exposed on /actuator/prometheus")
    void transferCountersExposedInPrometheus() throws Exception {
        AuthTestHelper.TestUser user = authHelper.createCustomer("obs-tx");
        Account src = accountService.openAccount(
                "OBS-SRC-" + UUID.randomUUID().toString().substring(0, 8),
                user.id().toString(),
                "USD",
                5000L,
                user.id()
        );
        Account dst = accountService.openAccount(
                "OBS-DST-" + UUID.randomUUID().toString().substring(0, 8),
                user.id().toString(),
                "USD",
                0L,
                user.id()
        );

        double beforeCompleted = meterRegistry.counter("ledgercore.transfers.total", "status", "completed", "kind", "TRANSFER").count();
        TransferResult res = transferService.execute(new TransferCommand(
                "obs-tx-" + UUID.randomUUID(),
                src.getId(),
                dst.getId(),
                1000L,
                "USD"
        ));
        assertThat(res.status()).isEqualTo(TransferStatus.COMPLETED);

        double afterCompleted = meterRegistry.counter("ledgercore.transfers.total", "status", "completed", "kind", "TRANSFER").count();
        assertThat(afterCompleted).isEqualTo(beforeCompleted + 1.0);

        AuthTestHelper.TestUser admin = authHelper.createAdmin("obs-prom-admin");
        HttpResponse<String> promRes = get("/actuator/prometheus", admin.token());
        assertThat(promRes.statusCode()).isEqualTo(200);
        assertThat(promRes.body()).contains("ledgercore_transfers_total");
    }

    private HttpResponse<String> get(String path, String bearerToken) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder()
                .uri(URI.create("http://127.0.0.1:" + port + path))
                .GET();
        if (bearerToken != null) {
            builder.header("Authorization", "Bearer " + bearerToken);
        }
        return httpClient.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }
}
