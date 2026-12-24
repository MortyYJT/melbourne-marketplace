package com.melbournemarketplace.app;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;

abstract class DraftHttpSupport extends AppInfrastructure {
    @LocalServerPort int port;
    @Autowired ObjectMapper json;
    @Autowired JdbcTemplate jdbc;
    @Autowired ListingCommands commands;
    AuthHttp api;
    UUID owner;
    String access;
    final String key = UUID.randomUUID().toString();

    @BeforeEach
    void signIn() throws Exception {
        api = new AuthHttp(port, json);
        owner = UUID.fromString(api.register().required("userId").asText());
        access = api.expect(api.login(), 200).required("accessToken").asText();
    }

    HttpResponse<String> post(String token, String body, String... keys) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/api/v1/listings"))
                .header("X-User-Id", UUID.randomUUID().toString()).header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body));
        if (token != null) request.header("Authorization", "Bearer " + token);
        for (var header : keys) request.header("Idempotency-Key", header);
        return api.send(request);
    }

    JsonNode created(String body, String requestKey) throws Exception {
        var response = post(access, body, requestKey);
        var result = api.expect(response, 201);
        assertThat(result.size()).isEqualTo(4);
        assertThat(result.required("status").asText()).isEqualTo("DRAFT");
        assertThat(result.required("readVersion").longValue()).isOne();
        assertThat(result.required("contentVersion").longValue()).isOne();
        UUID.fromString(result.required("listingId").asText());
        return result;
    }

    void error(HttpResponse<String> response, int status, String code, boolean retryable) throws Exception {
        assertThat(response.statusCode()).isEqualTo(status);
        var body = json.readTree(response.body());
        assertThat(body.size()).isEqualTo(4);
        assertThat(body.required("code").asText()).isEqualTo(code);
        assertThat(body.required("message").asText()).isNotBlank();
        assertThat(body.required("correlationId").asText()).isEqualTo("auth-test");
        assertThat(body.required("retryable").booleanValue()).isEqualTo(retryable);
        assertThat(response.body().contains(key)).isFalse();
    }

    UUID photo(UUID actor) {
        var id = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO photos(id,owner_id,request_key,request_hash,object_key,thumb_key,image_status,
                    thumb_status,bytes,width,height,ready_at,image_cleanup_at,thumb_cleanup_at)
                VALUES (?, ?, ?, 'fixture', ?, ?, 'READY','READY',100,10,10,clock_timestamp(),
                    now()+interval '1 day',now()+interval '1 day')
                """, id, actor, id.toString(), "large/" + id, "small/" + id);
        return id;
    }
}
