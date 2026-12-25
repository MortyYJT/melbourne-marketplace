package com.melbournemarketplace.app;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "marketplace.limits.enabled=true", "marketplace.limits.read=1"})
class ServerControlsTests extends AppInfrastructure {
    @Test
    void exhaustedReadBudgetDoesNotBlockSignIn(@LocalServerPort int port) throws Exception {
        String base = "http://127.0.0.1:" + port + "/api/v1/";
        var client = HttpClient.newHttpClient();
        var read = HttpRequest.newBuilder(URI.create(base + "categories")).build();
        assertThat(client.send(read, HttpResponse.BodyHandlers.discarding()).statusCode()).isEqualTo(200);
        var denied = client.send(read, HttpResponse.BodyHandlers.ofString());
        assertThat(denied.statusCode()).isEqualTo(429);
        assertThat(denied.body()).contains("RATE_LIMITED", "correlationId");
        var login = HttpRequest.newBuilder(URI.create(base + "auth/login")).header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString("{}")).build();
        assertThat(client.send(login, HttpResponse.BodyHandlers.discarding()).statusCode()).isEqualTo(400);
    }
}
