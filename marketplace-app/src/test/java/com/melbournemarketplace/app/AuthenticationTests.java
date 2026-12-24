package com.melbournemarketplace.app;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.JWSObject;
import com.nimbusds.jose.Payload;
import com.nimbusds.jose.crypto.RSASSASigner;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestComponent;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(AuthenticationTests.Probe.class)
class AuthenticationTests extends AppInfrastructure {
    @Autowired TestRestTemplate http;
    @Autowired ObjectMapper json;

    @TestComponent
    @RestController
    static class Probe {
        @GetMapping("/api/v1/test/principal")
        String principal(@AuthenticationPrincipal Jwt jwt) {
            return jwt.getSubject();
        }
    }

    @Test
    void onlyTheVerifiedSubjectCanSetTheRequestIdentity() throws Exception {
        var claims = claims();
        var response = request(sign(claims, KEYS));
        assertThat(response.getStatusCode().value()).isEqualTo(200);
        assertThat(response.getBody()).isEqualTo(claims.get("sub"));
        assertThat(response.getHeaders().getFirst("Set-Cookie")).isNull();
        assertThat(request(null).getStatusCode().value()).isEqualTo(401);
        assertThat(request(sign(claims, KeyPairGenerator.getInstance("RSA").generateKeyPair()))
                .getStatusCode().value()).isEqualTo(401);
    }

    @Test
    void invalidOrExpiredClaimsAndRevokedTokensAreRejected() throws Exception {
        var claims = claims();
        claims.remove("iat");
        assertThat(request(sign(claims, KEYS)).getStatusCode().value()).isEqualTo(401);
        claims = claims();
        claims.put("exp", Instant.now().minusSeconds(1).getEpochSecond());
        assertThat(request(sign(claims, KEYS)).getStatusCode().value()).isEqualTo(401);
        claims = claims();
        var token = sign(claims, KEYS);
        assertThat(request(token).getStatusCode().value()).isEqualTo(200);
        var result = REDIS.execInContainer("redis-cli", "SET", "v1:auth:deny:" + claims.get("jti"), "1", "EX", "60");
        assertThat(result.getStdout().trim()).isEqualTo("OK");
        assertThat(request(token).getStatusCode().value()).isEqualTo(401);
    }

    @Test
    void accessIsInvalidAtExpiryAndBeforeIssuance() throws Exception {
        var claims = claims();
        claims.put("exp", Instant.now().getEpochSecond());
        assertThat(request(sign(claims, KEYS)).getStatusCode().value()).isEqualTo(401);
        claims = claims();
        claims.put("iat", Instant.now().plusSeconds(60).getEpochSecond());
        assertThat(request(sign(claims, KEYS)).getStatusCode().value()).isEqualTo(401);
    }

    @Test
    void missingAuthenticationReturnsTheContractError() throws Exception {
        var response = request(null);
        assertThat(response.getStatusCode().value()).isEqualTo(401);
        assertThat(response.getHeaders().getFirst("X-Correlation-Id")).isEqualTo("missing-or-denied");
        var error = json.readTree(response.getBody());
        assertThat(error.path("correlationId").asText()).isEqualTo("missing-or-denied");
        assertThat(error.path("code").asText()).isEqualTo("UNAUTHENTICATED");
        assertThat(error.path("message").asText()).isNotBlank();
        assertThat(error.required("retryable").booleanValue()).isFalse();
    }

    @Test
    void identityStoreFailureNeverAdmitsAnOtherwiseValidToken() throws Exception {
        var token = sign(claims(), KEYS);
        assertThat(request(token).getStatusCode().value()).isEqualTo(200);
        try {
            redisPermission("-exists");
            var response = request(token);
            assertThat(response.getStatusCode().value()).isEqualTo(503);
            var error = json.readTree(response.getBody());
            assertThat(error.path("correlationId").asText()).isEqualTo("missing-or-denied");
            assertThat(error.path("code").asText()).isEqualTo("DEPENDENCY_UNAVAILABLE");
            assertThat(error.required("retryable").booleanValue()).isTrue();
        } finally {
            redisPermission("+exists");
        }
        assertThat(request(token).getStatusCode().value()).isEqualTo(200);
    }

    private void redisPermission(String command) throws Exception {
        var result = REDIS.execInContainer("redis-cli", "ACL", "SETUSER", "default", command);
        assertThat(result.getStdout().trim()).isEqualTo("OK");
    }

    private ResponseEntity<String> request(String token) {
        var headers = new HttpHeaders();
        headers.set("X-Correlation-Id", "missing-or-denied");
        headers.set("X-User-Id", UUID.randomUUID().toString());
        if (token != null) headers.setBearerAuth(token);
        return http.exchange("/api/v1/test/principal", HttpMethod.GET, new HttpEntity<>(headers), String.class);
    }

    private Map<String, Object> claims() {
        var now = Instant.now();
        return new HashMap<>(Map.of("sub", UUID.randomUUID().toString(), "jti", UUID.randomUUID().toString(),
                "iat", now.minusSeconds(30).getEpochSecond(), "exp", now.plusSeconds(900).getEpochSecond()));
    }

    private String sign(Map<String, Object> claims, KeyPair keys) throws Exception {
        var token = new JWSObject(new JWSHeader(JWSAlgorithm.RS256), new Payload(claims));
        token.sign(new RSASSASigner(keys.getPrivate()));
        return token.serialize();
    }
}
