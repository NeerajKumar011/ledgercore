package com.ledgercore.observability;

import com.ledgercore.TestcontainersConfiguration;
import com.ledgercore.api.AuthTestHelper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.TestPropertySource;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(TestcontainersConfiguration.class)
@TestPropertySource(properties = {
        "springdoc.api-docs.enabled=true",
        "springdoc.swagger-ui.enabled=true"
})
class OpenApiEnabledIntegrationTest {

    @LocalServerPort
    private int port;

    @Autowired
    private AuthTestHelper authHelper;

    private final HttpClient httpClient = HttpClient.newHttpClient();

    @Test
    @DisplayName("When OpenAPI is enabled locally, /v3/api-docs and /swagger-ui/index.html serve docs behind authentication")
    void openApiServesSpecWhenEnabled() throws Exception {
        HttpResponse<String> unauth = get("/v3/api-docs", null);
        assertThat(unauth.statusCode()).isEqualTo(401);

        AuthTestHelper.TestUser user = authHelper.createCustomer("openapi-user");
        HttpResponse<String> spec = get("/v3/api-docs", user.token());
        assertThat(spec.statusCode()).isEqualTo(200);
        assertThat(spec.body()).contains("LedgerCore API");
        assertThat(spec.body()).contains("/api/v1/transfers");

        HttpResponse<String> ui = get("/swagger-ui/index.html", user.token());
        assertThat(ui.statusCode()).isEqualTo(200);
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
