package com.melbournemarketplace.user;

import com.melbournemarketplace.commontest.CommonWebTestApplication;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(classes = CommonWebTestApplication.class, webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "marketplace.internal-token=test-secret")
@Import(InternalTokenServerTests.ProbeController.class)
class InternalTokenServerTests {
    @LocalServerPort int port;
    @Autowired ObjectMapper mapper;

    @ParameterizedTest
    @ValueSource(strings = {"/internal;x/probe", "/%69nternal/probe", "/internal/probe/",
            "//internal/probe", "/x/../internal/probe"})
    void tomcatNormalizedInternalPathsStillRequireToken(String path) throws Exception {
        try (var client = HttpClient.newHttpClient()) {
            for (String token : new String[]{"", "wrong", "test-secret"}) {
                var request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                        .header("X-Correlation-Id", "raw-path-42");
                if (!token.isEmpty()) {
                    request.header("X-Internal-Token", token);
                }
                var response = client.send(request.GET().build(), HttpResponse.BodyHandlers.ofString());
                // With a valid token, MVC still returns 404 for dot/double-slash raw paths.
                // Authentication must run before that routing decision.
                assertThat(response.statusCode()).as("path=%s token=%s", path, token)
                        .isEqualTo(token.equals("test-secret")
                                ? (path.startsWith("//") || path.contains("/../") ? 404 : 200)
                                : 401);
                assertThat(response.headers().firstValue("X-Correlation-Id")).contains("raw-path-42");
                if (response.statusCode() == 401) {
                    assertThat(response.headers().firstValue("Content-Type").orElseThrow())
                            .startsWith("application/problem+json");
                    var body = mapper.readTree(response.body());
                    assertThat(body.path("code").asText()).isEqualTo("UNAUTHENTICATED");
                    assertThat(body.path("correlationId").asText()).isEqualTo("raw-path-42");
                } else if (response.statusCode() == 200) {
                    assertThat(response.body()).isEqualTo("ok");
                }
            }
        }
    }

    @RestController
    static class ProbeController {
        @GetMapping({"/internal/probe", "/internal/probe/"})
        String internal() { return "ok"; }
    }
}
