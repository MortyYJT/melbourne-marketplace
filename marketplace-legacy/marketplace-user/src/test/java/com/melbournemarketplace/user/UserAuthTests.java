package com.melbournemarketplace.user;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.source.ImmutableJWKSet;
import java.security.KeyPairGenerator;
import java.security.interfaces.RSAPrivateKey;
import java.security.interfaces.RSAPublicKey;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.CyclicBarrier;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.oauth2.jose.jws.SignatureAlgorithm;
import org.springframework.security.oauth2.jwt.*;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import java.util.concurrent.atomic.AtomicBoolean;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.hamcrest.Matchers.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest
@AutoConfigureMockMvc
class UserAuthTests extends UserInfrastructureTest {
    @Autowired MockMvc mvc;
    @MockitoSpyBean PasswordEncoder passwords;
    @Autowired ObjectMapper mapper;
    @Autowired JdbcTemplate jdbc;
    @Autowired org.redisson.api.RedissonClient redis;

    @Test
    void registrationLoginProfilesPatchAndPublicPrivacy() throws Exception {
        String email = email();
        var user = register(email);
        String id = user.path("id").asText();
        assertThat(UUID.fromString(id).version()).isEqualTo(7);
        assertThat(user.path("createdAt").asText()).endsWith("Z");
        assertThat(user.has("defaultSuburb")).isTrue();
        assertThat(user.path("defaultSuburb").isNull()).isTrue();
        String hash = jdbc.queryForObject("select password_hash from users where email = ?", String.class, email);
        assertThat(hash).startsWith("$2a$10$");
        assertThat(new BCryptPasswordEncoder().matches("password-123", hash)).isTrue();
        var pair = login(email.toUpperCase());
        String access = pair.path("accessToken").asText();
        assertThat(pair.path("accessTokenExpiresIn").asInt()).isEqualTo(900);
        assertThat(pair.path("tokenType").asText()).isEqualTo("Bearer");
        var jwt = com.nimbusds.jwt.SignedJWT.parse(access);
        assertThat(jwt.getHeader().getAlgorithm().getName()).isEqualTo("RS256");
        assertThat(jwt.getHeader().getKeyID()).isEqualTo("integration-key");
        assertThat(jwt.getJWTClaimsSet().getSubject()).isEqualTo(id);
        assertThat(jwt.getJWTClaimsSet().getJWTID()).isNotBlank();
        assertThat(jwt.getJWTClaimsSet().getExpirationTime().toInstant().getEpochSecond()
                - jwt.getJWTClaimsSet().getIssueTime().toInstant().getEpochSecond()).isEqualTo(900);
        mvc.perform(get("/api/v1/users/me").header("Authorization", bearer(access)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.email").value(email))
                .andExpect(jsonPath("$.createdAt").value(user.path("createdAt").asText()));
        mvc.perform(patch("/api/v1/users/me").header("Authorization", bearer(access))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"displayName\":\"Morty\",\"defaultSuburb\":\"Carlton\"}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.displayName").value("Morty"))
                .andExpect(jsonPath("$.defaultSuburb").value("Carlton"));
        mvc.perform(patch("/api/v1/users/me").header("Authorization", bearer(access))
                        .contentType(MediaType.APPLICATION_JSON).content("{\"defaultSuburb\":null}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.displayName").value("Morty"))
                .andExpect(jsonPath("$.defaultSuburb").value(nullValue()));
        mvc.perform(patch("/api/v1/users/me").header("Authorization", bearer(access))
                        .contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.displayName").value("Morty"));
        mvc.perform(get("/api/v1/users/" + id))
                .andExpect(status().isOk()).andExpect(jsonPath("$.email").doesNotExist())
                .andExpect(jsonPath("$.passwordHash").doesNotExist())
                .andExpect(jsonPath("$.displayName").value("Morty"));
    }

    @Test
    void expiredBearerDoesNotBlockLogin() throws Exception {
        String email = email();
        var user = register(email);
        String expired = signed(user.path("id").asText(), KEYS, Instant.now().minusSeconds(120));
        mvc.perform(json(post("/api/v1/auth/login"), Map.of("email", email, "password", "password-123"))
                        .header("Authorization", bearer(expired)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.accessToken").isNotEmpty());
    }

    @Test
    void expiredBearerDoesNotBlockRefreshButStillCannotReadMe() throws Exception {
        String email = email();
        var user = register(email);
        var pair = login(email);
        String expired = signed(user.path("id").asText(), KEYS, Instant.now().minusSeconds(120));
        mvc.perform(refreshRequest(pair.path("refreshToken").asText()).header("Authorization", bearer(expired)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.refreshToken", not(pair.path("refreshToken").asText())));
        problem(get("/api/v1/users/me").header("Authorization", bearer(expired)), 401, "UNAUTHENTICATED");
    }

    @Test
    void expiredBearerDoesNotBlockPublicProfile() throws Exception {
        String id = register(email()).path("id").asText();
        String expired = signed(id, KEYS, Instant.now().minusSeconds(120));
        mvc.perform(get("/api/v1/users/" + id).header("Authorization", bearer(expired)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.id").value(id))
                .andExpect(jsonPath("$.email").doesNotExist());
    }

    @Test
    void loginPasswordMatchRunsOutsideDatabaseTransaction() throws Exception {
        String email = email();
        register(email);
        var matchedInsideTransaction = new AtomicBoolean();
        doAnswer(invocation -> {
            matchedInsideTransaction.set(TransactionSynchronizationManager.isActualTransactionActive());
            return invocation.callRealMethod();
        }).when(passwords).matches(anyString(), anyString());
        login(email);
        assertThat(matchedInsideTransaction).isFalse();
    }

    @Test
    void caseInsensitiveDuplicateEmailHasDatabaseBackedConflict() throws Exception {
        String email = email();
        register(email);
        problem(json(post("/api/v1/auth/register"), Map.of("email", email.toUpperCase(),
                "password", "password-123", "displayName", "Other")), 409, "CONFLICT");
        assertThat(jdbc.queryForObject("select count(*) from users where lower(email)=lower(?)", Integer.class, email))
                .isEqualTo(1);
    }

    @Test
    void concurrentRegistrationsHaveOneWinner() throws Exception {
        String email = email();
        var barrier = new CyclicBarrier(2);
        try (var executor = Executors.newFixedThreadPool(2)) {
            var tasks = List.of(email, email.toUpperCase()).stream().map(address -> executor.submit(() -> {
                barrier.await();
                return mvc.perform(json(post("/api/v1/auth/register"), Map.of("email", address,
                        "password", "password-123", "displayName", "User"))).andReturn().getResponse().getStatus();
            })).toList();
            assertThat(List.of(tasks.get(0).get(), tasks.get(1).get())).containsExactlyInAnyOrder(201, 409);
        }
    }

    @Test
    void unknownEmailAndWrongPasswordReturnIdenticalUnauthorizedDetails() throws Exception {
        String email = email();
        register(email);
        for (String address : List.of(email, email())) {
            var result = problem(json(post("/api/v1/auth/login"),
                    Map.of("email", address, "password", "wrong-password")), 401, "UNAUTHENTICATED");
            assertThat(body(result).path("detail").asText()).isEqualTo("Invalid email or password.");
        }
    }

    @Test
    void refreshRotationReuseRevokesWholeFamilyButNotAnotherLoginFamily() throws Exception {
        String email = email();
        register(email);
        var first = login(email);
        var independent = login(email);
        var replacement = refresh(first.path("refreshToken").asText());
        assertThat(replacement.path("refreshToken").asText()).isNotEqualTo(first.path("refreshToken").asText());
        assertThat(base64Bytes(first.path("refreshToken").asText())).hasSize(32);
        assertThat(jdbc.queryForObject("select count(*) from refresh_tokens where token_hash = ?", Integer.class,
                first.path("refreshToken").asText())).isZero();
        problem(refreshRequest(first.path("refreshToken").asText()), 401, "UNAUTHENTICATED");
        problem(refreshRequest(replacement.path("refreshToken").asText()), 401, "UNAUTHENTICATED");
        refresh(independent.path("refreshToken").asText());
    }

    @Test
    void concurrentRefreshConsumesOnceAndReuseRevokesItsSuccessor() throws Exception {
        String email = email();
        register(email);
        String token = login(email).path("refreshToken").asText();
        var barrier = new CyclicBarrier(2);
        try (var executor = Executors.newFixedThreadPool(2)) {
            var futures = List.of(1, 2).stream().map(i -> executor.submit(() -> {
                barrier.await();
                return mvc.perform(refreshRequest(token)).andReturn();
            })).toList();
            var results = List.of(futures.get(0).get(), futures.get(1).get());
            assertThat(results.stream().map(r -> r.getResponse().getStatus()).toList())
                    .containsExactlyInAnyOrder(200, 401);
            var winner = results.stream().filter(r -> r.getResponse().getStatus() == 200).findFirst().orElseThrow();
            problem(refreshRequest(body(winner).path("refreshToken").asText()), 401, "UNAUTHENTICATED");
        }
    }

    @Test
    void expiredAndUnknownRefreshTokensAreRejected() throws Exception {
        String email = email();
        register(email);
        String token = login(email).path("refreshToken").asText();
        jdbc.update("update refresh_tokens set expires_at = now() - interval '1 minute'");
        problem(refreshRequest(token), 401, "UNAUTHENTICATED");
        problem(refreshRequest("unknown"), 401, "UNAUTHENTICATED");
    }

    @Test
    void logoutRevokesFamilyAndDenylistsOnlyPresentedAccessJtiWithRemainingTtl() throws Exception {
        String email = email();
        register(email);
        var original = login(email);
        var rotated = refresh(original.path("refreshToken").asText());
        String access = rotated.path("accessToken").asText();
        mvc.perform(json(post("/api/v1/auth/logout"), Map.of("refreshToken", original.path("refreshToken").asText()))
                        .header("Authorization", bearer(access)))
                .andExpect(status().isNoContent()).andExpect(content().string(""));
        problem(refreshRequest(rotated.path("refreshToken").asText()), 401, "UNAUTHENTICATED");
        String jti = com.nimbusds.jwt.SignedJWT.parse(access).getJWTClaimsSet().getJWTID();
        var denied = redis.getBucket("auth:deny:" + jti, org.redisson.client.codec.StringCodec.INSTANCE);
        assertThat(denied.get()).isEqualTo("1");
        assertThat(denied.remainTimeToLive()).isBetween(1L, 900_000L);
        // Gateway enforces the denylist; direct MVC service calls still verify signature/expiry only.
        mvc.perform(get("/api/v1/users/me").header("Authorization", bearer(access))).andExpect(status().isOk());
        mvc.perform(json(post("/api/v1/auth/logout"), Map.of("refreshToken", original.path("refreshToken").asText()))
                .header("Authorization", bearer(access))).andExpect(status().isNoContent());
    }

    @Test
    void logoutCannotRevokeAnotherUsersFamily() throws Exception {
        String owner = email();
        register(owner);
        var ownerPair = login(owner);
        String attacker = email();
        register(attacker);
        var attackerPair = login(attacker);
        problem(json(post("/api/v1/auth/logout"), Map.of("refreshToken", ownerPair.path("refreshToken").asText()))
                .header("Authorization", bearer(attackerPair.path("accessToken").asText())), 401, "UNAUTHENTICATED");
        refresh(ownerPair.path("refreshToken").asText());
    }

    @Test
    void expiredForgedAndMissingAccessTokensUseProblemContract() throws Exception {
        String email = email();
        var user = register(email);
        String id = user.path("id").asText();
        var generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        var forgedKeys = generator.generateKeyPair();
        for (String access : List.of(signed(id, KEYS, Instant.now().minusSeconds(120)),
                signed(id, forgedKeys, Instant.now().plusSeconds(900)), "not-a-jwt")) {
            problem(get("/api/v1/users/me").header("Authorization", bearer(access)), 401, "UNAUTHENTICATED");
        }
        problem(get("/api/v1/users/me"), 401, "UNAUTHENTICATED");
    }

    @Test
    void accessTokensRequireAllFourContractClaims() throws Exception {
        String id = register(email()).path("id").asText();
        for (String missing : List.of("sub", "jti", "iat", "exp")) {
            var claims = JwtClaimsSet.builder().subject(id).id(UUID.randomUUID().toString())
                    .issuedAt(Instant.now()).expiresAt(Instant.now().plusSeconds(900))
                    .claims(values -> values.remove(missing)).build();
            problem(get("/api/v1/users/me").header("Authorization", bearer(encode(KEYS, claims))),
                    401, "UNAUTHENTICATED");
        }
    }

    @Test
    void nullIssuedAtIsNotSynthesizedByClaimConversion() throws Exception {
        String id = register(email()).path("id").asText();
        var payload = new java.util.HashMap<String, Object>();
        payload.put("sub", id);
        payload.put("jti", UUID.randomUUID().toString());
        payload.put("exp", Instant.now().plusSeconds(900).getEpochSecond());
        payload.put("iat", null);
        var object = new com.nimbusds.jose.JWSObject(
                new com.nimbusds.jose.JWSHeader.Builder(com.nimbusds.jose.JWSAlgorithm.RS256)
                        .keyID("integration-key").build(), new com.nimbusds.jose.Payload(payload));
        object.sign(new com.nimbusds.jose.crypto.RSASSASigner((RSAPrivateKey) KEYS.getPrivate()));
        problem(get("/api/v1/users/me").header("Authorization", bearer(object.serialize())),
                401, "UNAUTHENTICATED");
    }

    @Test
    void requestBoundariesRejectBadPasswordsUnknownFieldsAndInvalidPatch() throws Exception {
        for (String password : List.of("short", "a".repeat(73), "界".repeat(25))) {
            problem(json(post("/api/v1/auth/register"), Map.of("email", email(), "password", password,
                    "displayName", "User")), 400, "VALIDATION_FAILED");
        }
        String email = email();
        register(email);
        String access = login(email).path("accessToken").asText();
        for (String patch : List.of("{\"displayName\":null}", "{\"displayName\":\" \"}",
                "{\"defaultSuburb\":\" \"}", "{\"email\":\"another@example.test\"}")) {
            problem(patch("/api/v1/users/me").header("Authorization", bearer(access))
                    .contentType(MediaType.APPLICATION_JSON).content(patch), 400, "VALIDATION_FAILED");
        }
    }

    @Test
    void jwksPublishesOnlyPublicRsaKeyWithSigningKid() throws Exception {
        var response = mvc.perform(get("/.well-known/jwks.json")).andExpect(status().isOk()).andReturn();
        var key = body(response).path("keys").get(0);
        assertThat(key.path("kid").asText()).isEqualTo("integration-key");
        assertThat(key.path("alg").asText()).isEqualTo("RS256");
        assertThat(key.path("use").asText()).isEqualTo("sig");
        assertThat(key.path("kty").asText()).isEqualTo("RSA");
        for (String secret : List.of("d", "p", "q", "dp", "dq", "qi")) assertThat(key.has(secret)).isFalse();
        var publicJwk = RSAKey.parse(mapper.convertValue(key, Map.class));
        assertThat(publicJwk.toRSAPublicKey()).isEqualTo(KEYS.getPublic());
    }

    private String signed(String user, java.security.KeyPair keys, Instant expiresAt) {
        return encode(keys, JwtClaimsSet.builder().subject(user).id(UUID.randomUUID().toString())
                .issuedAt(expiresAt.minusSeconds(900)).expiresAt(expiresAt).build());
    }

    private String encode(java.security.KeyPair keys, JwtClaimsSet claims) {
        var rsa = new RSAKey.Builder((RSAPublicKey) keys.getPublic())
                .privateKey((RSAPrivateKey) keys.getPrivate()).keyID("integration-key").build();
        var encoder = new NimbusJwtEncoder(new ImmutableJWKSet<>(new JWKSet(rsa)));
        return encoder.encode(JwtEncoderParameters.from(JwsHeader.with(SignatureAlgorithm.RS256)
                .keyId("integration-key").build(), claims)).getTokenValue();
    }

    private JsonNode register(String email) throws Exception {
        return body(mvc.perform(json(post("/api/v1/auth/register"), Map.of("email", email,
                        "password", "password-123", "displayName", "User")))
                .andExpect(status().isCreated()).andReturn());
    }

    private JsonNode login(String email) throws Exception {
        return body(mvc.perform(json(post("/api/v1/auth/login"), Map.of("email", email, "password", "password-123")))
                .andExpect(status().isOk()).andExpect(header().string("Cache-Control", containsString("no-store")))
                .andReturn());
    }

    private JsonNode refresh(String token) throws Exception {
        return body(mvc.perform(refreshRequest(token)).andExpect(status().isOk()).andReturn());
    }

    private MockHttpServletRequestBuilder refreshRequest(String token) throws Exception {
        return json(post("/api/v1/auth/refresh"), Map.of("refreshToken", token));
    }

    private MockHttpServletRequestBuilder json(MockHttpServletRequestBuilder request, Object value) throws Exception {
        return request.contentType(MediaType.APPLICATION_JSON).content(mapper.writeValueAsBytes(value));
    }

    private MvcResult problem(MockHttpServletRequestBuilder request, int status, String code) throws Exception {
        return mvc.perform(request.header("X-Correlation-Id", "auth-tests"))
                .andExpect(status().is(status)).andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.code").value(code)).andExpect(jsonPath("$.correlationId").value("auth-tests"))
                .andExpect(header().string("X-Correlation-Id", "auth-tests")).andReturn();
    }

    private JsonNode body(MvcResult result) throws Exception { return mapper.readTree(result.getResponse().getContentAsByteArray()); }
    private String email() { return "user-" + UUID.randomUUID() + "@example.test"; }
    private String bearer(String access) { return "Bearer " + access; }
    private byte[] base64Bytes(String token) { return java.util.Base64.getUrlDecoder().decode(token); }
}
