package com.melbournemarketplace.app;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.nimbusds.jwt.SignedJWT;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class AccountHttpTests extends AppInfrastructure {
    @Autowired JdbcTemplate jdbc;
    @Autowired PasswordEncoder passwords;
    AuthHttp api;

    @BeforeEach
    void setUp(@LocalServerPort int port, @Autowired ObjectMapper json) {
        api = new AuthHttp(port, json);
    }

    @Test
    void registrationStoresBCryptAndLoginReturnsOnlyTheContractFields() throws Exception {
        var account = api.register();
        assertThat(account.size()).isEqualTo(3);
        var id = UUID.fromString(account.required("userId").asText());
        assertThat(account.required("email").asText()).isEqualTo(api.email);
        assertThat(account.required("displayName").asText()).isEqualTo("Tester");
        var hash = jdbc.queryForObject("SELECT password_hash FROM users WHERE id=?", String.class, id);
        assertThat(passwords.matches(api.password, hash)).isTrue();
        api.expect(api.post("register", Map.of("email", api.email, "password", api.password,
                "displayName", "Other")), 409);

        var login = api.login();
        var session = api.expect(login, 200);
        assertThat(session.size()).isEqualTo(3);
        var access = session.required("accessToken").asText();
        var jwt = SignedJWT.parse(access);
        assertThat(jwt.getHeader().getAlgorithm().getName()).isEqualTo("RS256");
        var claims = jwt.getJWTClaimsSet();
        assertThat(claims.getSubject()).isEqualTo(id.toString());
        assertThat(claims.getJWTID()).isNotBlank();
        assertThat(claims.getStringClaim("sid")).isNotBlank();
        assertThat(claims.getExpirationTime().toInstant()).isEqualTo(claims.getIssueTime().toInstant().plusSeconds(900))
                .isEqualTo(Instant.parse(session.required("expiresAt").asText()));
        assertThat(session.required("csrfToken").asText().length()).isGreaterThanOrEqualTo(32);
        var cookies = login.headers().allValues("Set-Cookie");
        assertThat(cookies.size()).isOne();
        assertThat(cookies.getFirst().substring(cookies.getFirst().indexOf(';')))
                .contains("Path=/api/v1/auth", "Secure", "HttpOnly", "SameSite=Strict", "Max-Age=1209600")
                .doesNotContain("Domain=");
        assertThat(cookies.getFirst().startsWith("refresh_token=")).isTrue();
        var raw = cookies.getFirst().split(";", 2)[0].substring("refresh_token=".length());
        assertThat(raw.length()).isGreaterThanOrEqualTo(43);
        assertThat(login.body().contains(raw)).isFalse();
        assertThat(jdbc.queryForObject("""
                SELECT token_hash <> ? AND expires_at-issued_at=interval '336 hours'
                  FROM refresh_tokens WHERE family_id=?
                """, Boolean.class, raw, UUID.fromString(claims.getStringClaim("sid")))).isTrue();
        api.expect(api.me(null), 401);
        assertThat(api.expect(api.me(access), 200)).isEqualTo(account);
        var suburb = UUID.randomUUID();
        jdbc.update("INSERT INTO suburbs VALUES (?,?,'Test','0300','1',0,0)", suburb, suburb.toString());
        jdbc.update("UPDATE users SET default_suburb_id=? WHERE id=?", suburb, id);
        assertThat(api.expect(api.me(access), 200).required("defaultSuburbId").asText()).isEqualTo(suburb.toString());
    }

    @Test
    void wrongPasswordAndUnknownEmailReturnTheSameSafeFailure() throws Exception {
        var unknown = api.expect(api.login(), 401);
        api.register();
        assertThat(api.expect(api.post("login", Map.of("email", api.email, "password", "wrong")), 401))
                .isEqualTo(unknown);
        assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM refresh_families f JOIN users u ON f.user_id=u.id WHERE u.email=?
                """, Integer.class, api.email)).isZero();
    }

    @Test
    void invalidJsonUnknownFieldsAndInvalidCredentialsCannotCreateAnAccount() throws Exception {
        api.expect(api.post("register", "{"), 400);
        api.expect(api.post("register", Map.of("email", api.email, "password", api.password,
                "displayName", "Test", "userId", UUID.randomUUID())), 400);
        api.expect(api.post("register", Map.of("email", api.email, "password", 123,
                "displayName", "Test")), 400);
        api.expect(api.post("register", Map.of("email", "invalid", "password", api.password,
                "displayName", "Test")), 422);
        api.expect(api.post("register", Map.of("email", api.email, "password", api.password,
                "displayName", "  ")), 422);
        for (var invalid : new String[]{"", "é".repeat(37)}) {
            api.expect(api.post("register", Map.of("email", api.email, "password", invalid, "displayName", "T")), 422);
        }
        api.register();
    }

    @Test
    void credentialsMustBeOneUnambiguousJsonObject() throws Exception {
        String request = """
                {"email":"%s","password":"value","displayName":"Tester"}
                """.formatted(api.email);
        api.expect(api.post("register", request + "{}"), 400);
        api.expect(api.post("register", request.replace("{", "{\"password\":\"duplicate\",")), 400);
        api.register();
    }
}
