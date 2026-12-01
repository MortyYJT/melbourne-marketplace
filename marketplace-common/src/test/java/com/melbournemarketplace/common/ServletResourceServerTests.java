package com.melbournemarketplace.common;

import com.nimbusds.jose.*;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.jwk.*;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.interfaces.RSAPrivateKey;
import java.security.interfaces.RSAPublicKey;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest(classes = ServletResourceServerTests.App.class, properties = "marketplace.internal-token=internal-secret")
@AutoConfigureMockMvc
class ServletResourceServerTests {
    static final KeyPair KEYS;
    static final HttpServer JWKS;
    static {
        try {
            var generator = KeyPairGenerator.getInstance("RSA");
            generator.initialize(2048);
            KEYS = generator.generateKeyPair();
            var key = new RSAKey.Builder((RSAPublicKey) KEYS.getPublic()).keyID("shared-key")
                    .keyUse(KeyUse.SIGNATURE).algorithm(JWSAlgorithm.RS256).build();
            byte[] bytes = new JWKSet(key).toString().getBytes(java.nio.charset.StandardCharsets.UTF_8);
            JWKS = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
            JWKS.createContext("/.well-known/jwks.json", exchange -> {
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, bytes.length);
                try (var output = exchange.getResponseBody()) { output.write(bytes); }
            });
            JWKS.start();
        } catch (Exception exception) { throw new ExceptionInInitializerError(exception); }
    }

    @DynamicPropertySource
    static void keys(DynamicPropertyRegistry properties) {
        properties.add("marketplace.auth.jwk-set-uri",
                () -> "http://localhost:" + JWKS.getAddress().getPort() + "/.well-known/jwks.json");
    }

    @Autowired MockMvc mvc;
    @AfterAll static void stopKeys() { JWKS.stop(0); }

    @Test
    void servletServiceIndependentlyAuthenticatesJwtFromPrivateJwks() throws Exception {
        String user = UUID.randomUUID().toString();
        mvc.perform(get("/probe/private").header("Authorization", "Bearer " + token(user, false, false)))
                .andExpect(status().isOk()).andExpect(content().string(user));
    }

    @Test
    void directCallsWithoutTokensCannotBypassTheGateway() throws Exception {
        mvc.perform(get("/probe/private").header("X-Correlation-Id", "direct-42"))
                .andExpect(status().isUnauthorized()).andExpect(jsonPath("$.code").value("UNAUTHENTICATED"))
                .andExpect(jsonPath("$.correlationId").value("direct-42"))
                .andExpect(header().string("X-Correlation-Id", "direct-42"));
    }

    @Test
    void expiredTokensAndMissingRawIatAreRejected() throws Exception {
        for (String token : new String[]{token(UUID.randomUUID().toString(), true, false),
                token(UUID.randomUUID().toString(), false, true)}) {
            mvc.perform(get("/probe/private").header("Authorization", "Bearer " + token))
                    .andExpect(status().isUnauthorized()).andExpect(jsonPath("$.code").value("UNAUTHENTICATED"));
        }
    }

    @Test
    void internalRoutesStillUseTheSeparateInternalTokenFilter() throws Exception {
        mvc.perform(get("/internal/probe")).andExpect(status().isUnauthorized());
        mvc.perform(get("/internal/probe").header("X-Internal-Token", "internal-secret"))
                .andExpect(status().isOk()).andExpect(content().string("internal"));
    }

    private String token(String user, boolean expired, boolean missingIat) throws Exception {
        var claims = new HashMap<String, Object>(Map.of("sub", user, "jti", UUID.randomUUID().toString(),
                "iat", Instant.now().minusSeconds(30).getEpochSecond(),
                "exp", Instant.now().plusSeconds(expired ? -1 : 900).getEpochSecond()));
        if (missingIat) claims.remove("iat");
        var object = new JWSObject(new JWSHeader.Builder(JWSAlgorithm.RS256).keyID("shared-key").build(),
                new Payload(claims));
        object.sign(new RSASSASigner((RSAPrivateKey) KEYS.getPrivate()));
        return object.serialize();
    }

    @Configuration(proxyBeanMethods = false)
    @EnableAutoConfiguration
    @Import(Probe.class)
    static class App {}

    @RestController
    static class Probe {
        @GetMapping("/probe/private") String privatePath(@AuthenticationPrincipal Jwt jwt) { return jwt.getSubject(); }
        @GetMapping("/internal/probe") String internal() { return "internal"; }
    }
}
