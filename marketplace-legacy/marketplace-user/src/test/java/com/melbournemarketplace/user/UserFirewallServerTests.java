package com.melbournemarketplace.user;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class UserFirewallServerTests extends UserInfrastructureTest {
    @LocalServerPort int port;
    @Autowired ObjectMapper mapper;

    @ParameterizedTest
    @ValueSource(strings = {"//api/v1/users/me", "/api/v1/./users/me",
            "/api/v1/auth/../users/me", "/api/v1/users/me;x", "/api/v1/%2e%2e/users/me"})
    void realTomcatFirewallRejectionsKeepTheOriginalCorrelationId(String path) throws Exception {
        try (var client = HttpClient.newHttpClient()) {
            var request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                    .header("X-Correlation-Id", "servlet-path-42").GET().build();
            var response = client.send(request, HttpResponse.BodyHandlers.ofString());
            assertThat(response.statusCode()).as(path).isEqualTo(400);
            assertThat(response.headers().firstValue("Content-Type").orElseThrow())
                    .startsWith("application/problem+json");
            assertThat(response.headers().firstValue("X-Correlation-Id")).contains("servlet-path-42");
            var problem = mapper.readTree(response.body());
            assertThat(problem.path("code").asText()).isEqualTo("VALIDATION_FAILED");
            assertThat(problem.path("correlationId").asText()).isEqualTo("servlet-path-42");
            assertThat(problem.path("instance").asText()).isEqualTo(path);
        }
    }

    @Test
    void missingCorrelationIdIsGeneratedForRejectedPaths() throws Exception {
        try (var client = HttpClient.newHttpClient()) {
            var request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/api/v1/users/me;x"))
                    .GET().build();
            var response = client.send(request, HttpResponse.BodyHandlers.ofString());
            assertThat(response.statusCode()).isEqualTo(400);
            String id = response.headers().firstValue("X-Correlation-Id").orElseThrow();
            assertThat(UUID.fromString(id).version()).isEqualTo(4);
            assertThat(mapper.readTree(response.body()).path("correlationId").asText()).isEqualTo(id);
        }
    }
}
