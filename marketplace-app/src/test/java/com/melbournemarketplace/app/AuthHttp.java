package com.melbournemarketplace.app;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Map;
import java.util.UUID;

final class AuthHttp {
    static final String ORIGIN = "https://market.example.invalid";
    private static final HttpClient CLIENT = HttpClient.newHttpClient();
    private final ObjectMapper json;
    private final String base;
    final String email = UUID.randomUUID() + "@example.invalid";
    final String password = UUID.randomUUID().toString();

    AuthHttp(int port, ObjectMapper json) {
        base = "http://localhost:" + port + "/api/v1";
        this.json = json;
    }

    HttpResponse<String> post(String action, Object body) throws Exception {
        String payload = body instanceof String raw ? raw : json.writeValueAsString(body);
        return send(request(action).header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(payload)));
    }

    JsonNode register() throws Exception {
        return expect(post("register", Map.of("email", " " + email.toUpperCase() + " ",
                "password", password, "displayName", "Tester")), 201);
    }

    HttpResponse<String> login() throws Exception {
        return post("login", Map.of("email", email, "password", password));
    }

    HttpResponse<String> me(String token) throws Exception {
        var request = HttpRequest.newBuilder(URI.create(base + "/users/me"))
                .header("X-User-Id", UUID.randomUUID().toString());
        if (token != null) request.header("Authorization", "Bearer " + token);
        return send(request.GET());
    }

    HttpResponse<String> profile(String method, String suffix, String token, Object body, UUID claimedUser)
            throws Exception {
        var request = HttpRequest.newBuilder(URI.create(base + "/users/me" + suffix));
        if (token != null) request.header("Authorization", "Bearer " + token);
        if (claimedUser != null) request.header("X-User-Id", claimedUser.toString());
        if (body == null) return send(request.method(method, HttpRequest.BodyPublishers.noBody()));
        return send(request.header("Content-Type", "application/json")
                .method(method, HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body))));
    }

    HttpRequest.Builder request(String action) {
        return HttpRequest.newBuilder(URI.create(base + "/auth/" + action))
                .POST(HttpRequest.BodyPublishers.noBody());
    }

    HttpResponse<String> send(HttpRequest.Builder request) throws Exception {
        return CLIENT.send(request.timeout(Duration.ofSeconds(15)).header("X-Correlation-Id", "auth-test").build(),
                HttpResponse.BodyHandlers.ofString());
    }

    JsonNode expect(HttpResponse<String> response, int status) throws Exception {
        assertThat(response.statusCode()).isEqualTo(status);
        assertThat(response.headers().firstValue("X-Correlation-Id")).contains("auth-test");
        var body = json.readTree(response.body());
        if (status >= 400) {
            assertThat(body.size()).isEqualTo(4);
            assertThat(body.required("code").asText()).isNotBlank();
            assertThat(body.required("message").asText()).isNotBlank();
            assertThat(body.required("correlationId").asText()).isEqualTo("auth-test");
            assertThat(body.required("retryable").booleanValue()).isEqualTo(status == 503);
            assertThat(response.body().contains(password)).isFalse();
            assertThat(response.headers().allValues("Set-Cookie").size()).isZero();
        }
        return body;
    }
}
