package com.melbournemarketplace.app;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.nimbusds.jwt.SignedJWT;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class SessionHttpTests extends AppInfrastructure {
    @Autowired JdbcTemplate jdbc;
    @LocalServerPort int port;
    @Autowired ObjectMapper json;
    private AuthHttp api;
    private Browser browser;

    private record Browser(String cookie, String csrf, String access, UUID family, String jti) {}

    @BeforeEach
    void setUp() throws Exception {
        api = new AuthHttp(port, json);
        api.register();
        browser = session(api.login());
    }

    private Browser session(HttpResponse<String> response) throws Exception {
        var body = api.expect(response, 200);
        var access = body.required("accessToken").asText();
        var claims = SignedJWT.parse(access).getJWTClaimsSet();
        var cookie = response.headers().firstValue("Set-Cookie").orElseThrow().split(";", 2)[0];
        return new Browser(cookie, body.required("csrfToken").asText(), access,
                UUID.fromString(claims.getStringClaim("sid")), claims.getJWTID());
    }

    private HttpRequest.Builder command(String action, String cookie, String csrf, String origin, String access) {
        var request = api.request(action);
        if (cookie != null) request.header("Cookie", cookie);
        if (csrf != null) request.header("X-CSRF-Token", csrf);
        if (origin != null) request.header("Origin", origin);
        if (access != null) request.header("Authorization", "Bearer " + access);
        return request;
    }

    private HttpResponse<String> refresh(Browser b) throws Exception {
        return api.send(command("refresh", b.cookie, b.csrf, AuthHttp.ORIGIN, null));
    }

    private HttpResponse<String> logout(Browser b) throws Exception {
        return api.send(command("logout", b.cookie, b.csrf, AuthHttp.ORIGIN, b.access));
    }

    private boolean revoked(Browser b) {
        return jdbc.queryForObject("SELECT revoked_at IS NOT NULL FROM refresh_families WHERE id=?",
                Boolean.class, b.family);
    }

    @Test
    void cookieCommandsRequireOneTrustedOriginAndTheProofForThisCookie() throws Exception {
        var other = session(api.login());
        for (var action : new String[]{"refresh", "logout"}) {
            String access = action.equals("logout") ? browser.access : null;
            var proof = browser.csrf;
            var cookie = browser.cookie;
            api.expect(api.send(command(action, null, proof, AuthHttp.ORIGIN, access)), 401);
            api.expect(api.send(command(action, cookie, null, AuthHttp.ORIGIN, access)), 403);
            api.expect(api.send(command(action, cookie, other.csrf, AuthHttp.ORIGIN, access)), 403);
            api.expect(api.send(command(action, cookie, proof, null, access)), 403);
            api.expect(api.send(command(action, cookie, proof, AuthHttp.ORIGIN + ".bad", access)), 403);
            api.expect(api.send(command(action, cookie, proof, AuthHttp.ORIGIN, access)
                    .header("Origin", "https://bad.invalid")), 403);
            api.expect(api.send(command(action, cookie, proof, AuthHttp.ORIGIN, access)
                    .header("X-CSRF-Token", other.csrf)), 403);
            api.expect(api.send(command(action, cookie + "; " + other.cookie, proof, AuthHttp.ORIGIN, access)), 401);
        }
        api.expect(api.send(command("logout", browser.cookie, browser.csrf, AuthHttp.ORIGIN, null)), 401);
        assertThat(revoked(browser)).isFalse();
        session(refresh(browser));
    }

    @Test
    void rotationReplacesBothSecretsAndReplayCommitsFamilyRevocation() throws Exception {
        var next = session(refresh(browser));
        assertThat(browser.cookie.equals(next.cookie)).isFalse();
        assertThat(browser.csrf.equals(next.csrf)).isFalse();
        assertThat(browser.jti.equals(next.jti)).isFalse();
        assertThat(next.family).isEqualTo(browser.family);
        assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM refresh_tokens WHERE family_id=? AND consumed_at IS NULL
                    AND expires_at-issued_at=interval '336 hours'
                """, Integer.class, browser.family)).isOne();
        api.expect(api.send(command("refresh", next.cookie, browser.csrf, AuthHttp.ORIGIN, null)), 403);
        api.expect(refresh(browser), 401);
        assertThat(revoked(next)).isTrue();
        api.expect(refresh(next), 401);
    }

    @Test
    void twoSimultaneousRefreshesYieldOneSuccessAndNoUsableDescendant() throws Exception {
        var start = new CyclicBarrier(2);
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var left = executor.submit(() -> { start.await(); return refresh(browser); });
            var right = executor.submit(() -> { start.await(); return refresh(browser); });
            var a = left.get();
            var b = right.get();
            assertThat(new int[]{a.statusCode(), b.statusCode()}).containsExactlyInAnyOrder(200, 401);
            var next = session(a.statusCode() == 200 ? a : b);
            assertThat(revoked(next)).isTrue();
            api.expect(refresh(next), 401);
        }
    }

    @Test
    void logoutChecksBothIdentityAndFamilyThenDeniesOnlyThisJtiForItsRemainingTime() throws Exception {
        var another = session(api.login());
        var otherUser = new AuthHttp(port, json);
        otherUser.register();
        var different = session(otherUser.login());
        for (Browser wrong : new Browser[]{another, different}) {
            api.expect(api.send(command("logout", browser.cookie, browser.csrf, AuthHttp.ORIGIN, wrong.access)), 401);
            assertThat(revoked(browser)).isFalse();
            assertThat(revoked(wrong)).isFalse();
            api.expect(api.me(wrong.access), 200);
        }
        var result = logout(browser);
        assertThat(result.statusCode()).isEqualTo(204);
        assertThat(result.body()).isEmpty();
        var cookie = result.headers().firstValue("Set-Cookie").orElseThrow();
        assertThat(cookie.startsWith("refresh_token=;")).isTrue();
        assertThat(cookie.substring(cookie.indexOf(';'))).contains("Max-Age=0", "Path=/api/v1/auth",
                "Secure", "HttpOnly", "SameSite=Strict");
        assertThat(revoked(browser)).isTrue();
        api.expect(api.me(browser.access), 401);
        api.expect(refresh(browser), 401);
        api.expect(api.me(another.access), 200);
        var ttl = REDIS.execInContainer("redis-cli", "PTTL", "v1:auth:deny:" + browser.jti);
        long expires = SignedJWT.parse(browser.access).getJWTClaimsSet().getExpirationTime().getTime();
        long remaining = expires - Instant.now().toEpochMilli();
        assertThat(Long.parseLong(ttl.getStdout().trim())).isBetween(remaining - 1000, remaining + 1000);
    }

    @Test
    void expiredRefreshCannotBeConsumedOrUsedForLogout() throws Exception {
        jdbc.update("""
                UPDATE refresh_tokens SET issued_at=now()-interval '336 hours', expires_at=now()
                WHERE family_id=?
                """, browser.family);
        api.expect(refresh(browser), 401);
        api.expect(logout(browser), 401);
        assertThat(jdbc.queryForObject("SELECT consumed_at IS NULL FROM refresh_tokens WHERE family_id=?",
                Boolean.class, browser.family)).isTrue();
    }

    @Test
    void logoutRacingRotationCannotLeaveARefreshableFamilyOrTheOldBearerUsable() throws Exception {
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var start = new CyclicBarrier(2);
            var rotate = executor.submit(() -> { start.await(); return refresh(browser); });
            var exit = executor.submit(() -> { start.await(); return logout(browser); });
            var result = rotate.get();
            assertThat(result.statusCode()).isIn(200, 401);
            assertThat(exit.get().statusCode()).isIn(204, 401);
            assertThat(revoked(browser)).isTrue();
            api.expect(api.me(browser.access), 401);
            if (result.statusCode() == 200) api.expect(refresh(session(result)), 401);
        }
    }

    @Test
    void aTimedOutDenyListReadIsRejectedWithoutWaitingForRedisRecovery() throws Exception {
        var paused = REDIS.execInContainer("redis-cli", "CLIENT", "PAUSE", "5000", "ALL");
        assertThat(paused.getStdout().trim()).isEqualTo("OK");
        try {
            api.expect(api.me(browser.access), 503);
        } finally {
            REDIS.execInContainer("redis-cli", "CLIENT", "UNPAUSE");
        }
        api.expect(api.me(browser.access), 200);
    }

    @Test
    void failedRedisReadsStopSessionIssuanceAndFailedWritesCannotReportLogoutSuccess() throws Exception {
        try {
            acl("-exists");
            api.expect(api.login(), 503);
            api.expect(refresh(browser), 503);
            api.expect(logout(browser), 503);
        } finally {
            acl("+exists");
        }
        try {
            acl("-set", "-psetex");
            api.expect(logout(browser), 503);
        } finally {
            acl("+set", "+psetex");
        }
        assertThat(revoked(browser)).isFalse();
        assertThat(logout(browser).statusCode()).isEqualTo(204);
    }

    private void acl(String... permissions) throws Exception {
        var command = new java.util.ArrayList<>(java.util.List.of("redis-cli", "ACL", "SETUSER", "default"));
        command.addAll(java.util.List.of(permissions));
        assertThat(REDIS.execInContainer(command.toArray(String[]::new)).getStdout().trim()).isEqualTo("OK");
    }

    @Test
    void aDatabaseFailureRollsBackConsumptionAndReturnsNoCookie() throws Exception {
        jdbc.execute("""
                CREATE FUNCTION reject_refresh() RETURNS trigger LANGUAGE plpgsql AS $$
                BEGIN RAISE EXCEPTION 'injected failure'; END; $$
                """);
        jdbc.execute("""
                CREATE TRIGGER reject_refresh BEFORE INSERT ON refresh_tokens
                FOR EACH ROW EXECUTE FUNCTION reject_refresh()
                """);
        try {
            api.expect(refresh(browser), 503);
        } finally {
            jdbc.execute("DROP TRIGGER reject_refresh ON refresh_tokens");
            jdbc.execute("DROP FUNCTION reject_refresh()");
        }
        session(refresh(browser));
    }

    @Test
    void expiryIsRecheckedAfterWaitingForTheFamilyLock() throws Exception {
        try (var executor = Executors.newVirtualThreadPerTaskExecutor();
             var owner = jdbc.getDataSource().getConnection()) {
            owner.setAutoCommit(false);
            try (var lock = owner.prepareStatement("SELECT id FROM refresh_families WHERE id=? FOR UPDATE")) {
                lock.setObject(1, browser.family);
                lock.executeQuery().close();
            }
            var pending = executor.submit(() -> refresh(browser));
            Awaitility.await().atMost(Duration.ofSeconds(5)).until(() -> jdbc.queryForObject("""
                    SELECT EXISTS(SELECT FROM pg_stat_activity WHERE datname=current_database()
                        AND wait_event_type='Lock' AND query LIKE '%refresh_families%FOR UPDATE%')
                    """, Boolean.class));
            try (var expire = owner.prepareStatement("""
                    UPDATE refresh_tokens SET issued_at=now()-interval '336 hours', expires_at=clock_timestamp()
                    WHERE family_id=?
                    """)) {
                expire.setObject(1, browser.family);
                assertThat(expire.executeUpdate()).isOne();
            }
            owner.commit();
            api.expect(pending.get(), 401);
        }
    }

    @Test
    void aConsumedTokenStillSignalsReplayAfterItsOwnExpiry() throws Exception {
        var next = session(refresh(browser));
        jdbc.update("""
                UPDATE refresh_tokens SET issued_at=now()-interval '15 days',
                    consumed_at=now()-interval '2 days', expires_at=now()-interval '1 day'
                WHERE family_id=? AND consumed_at IS NOT NULL
                """, browser.family);
        api.expect(logout(browser), 401);
        assertThat(revoked(browser)).isTrue();
        api.expect(refresh(next), 401);
    }

    @Test
    void retryAfterDeferredLogoutFailureIsBoundToTheOriginalRequest() throws Exception {
        failLogoutAtCommit();
        var other = session(api.login());
        api.expect(api.send(command("logout", other.cookie, other.csrf, AuthHttp.ORIGIN, browser.access)), 401);
        api.expect(api.send(command("logout", browser.cookie, browser.csrf, AuthHttp.ORIGIN, other.access)), 401);
        assertThat(revoked(other)).isFalse();
        api.expect(api.me(other.access), 200);

        api.expect(api.send(command("logout", browser.cookie, null, AuthHttp.ORIGIN, browser.access)), 401);
        api.expect(api.send(command("logout", browser.cookie, other.csrf, AuthHttp.ORIGIN, browser.access)), 401);
        api.expect(api.send(command("logout", browser.cookie, browser.csrf, null, browser.access)), 401);
        api.expect(api.send(command("logout", browser.cookie, browser.csrf, AuthHttp.ORIGIN + ".bad", browser.access)), 401);
        api.expect(api.send(command("logout", null, browser.csrf, AuthHttp.ORIGIN, browser.access)), 401);
        api.expect(api.send(command("logout", browser.cookie, browser.csrf, AuthHttp.ORIGIN, null)), 401);
        try {
            acl("-exists");
            api.expect(logout(browser), 503);
        } finally {
            acl("+exists");
        }
        assertRecoveredLogout();
    }

    @Test
    void recoveryDoesNotClearCookiesOnAnotherCommitOrDenyStoreFailure() throws Exception {
        failLogoutAtCommit();
        failLogoutAtCommit();
        try {
            acl("-get");
            api.expect(logout(browser), 503);
        } finally {
            acl("+get");
        }
        try {
            acl("-set", "-psetex");
            api.expect(logout(browser), 503);
        } finally {
            acl("+set", "+psetex");
        }
        assertRecoveredLogout();
    }

    @Test
    void onlyOneConcurrentRetryCanCompleteLogout() throws Exception {
        failLogoutAtCommit();
        var start = new CyclicBarrier(2);
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var left = executor.submit(() -> { start.await(); return logout(browser); });
            var right = executor.submit(() -> { start.await(); return logout(browser); });
            var a = left.get();
            var b = right.get();
            assertThat(new int[]{a.statusCode(), b.statusCode()}).containsExactlyInAnyOrder(204, 401);
            api.expect(a.statusCode() == 401 ? a : b, 401);
            assertThat(revoked(browser)).isTrue();
            api.expect(refresh(browser), 401);
        }
    }

    @Test
    void aGenericDenialDoesNotAuthorizeLogoutRecovery() throws Exception {
        var result = REDIS.execInContainer("redis-cli", "SET", "v1:auth:deny:" + browser.jti, "1", "EX", "60");
        assertThat(result.getStdout().trim()).isEqualTo("OK");
        api.expect(logout(browser), 401);
        assertThat(revoked(browser)).isFalse();
    }

    @Test
    void aSupersededCookieOrItsReplacementCannotFinishTheOriginalLogout() throws Exception {
        failLogoutAtCommit();
        var replacement = session(refresh(browser));
        api.expect(api.send(command("logout", replacement.cookie, replacement.csrf, AuthHttp.ORIGIN, browser.access)), 401);
        assertThat(revoked(browser)).isFalse();
        api.expect(logout(browser), 401);
        api.expect(refresh(browser), 401);
        assertThat(revoked(browser)).isTrue();
    }

    @Test
    void recoveryChecksTheCurrentCookieDeadlineUnderTheLock() throws Exception {
        failLogoutAtCommit();
        jdbc.update("""
                UPDATE refresh_tokens SET issued_at=now()-interval '336 hours', expires_at=now()
                WHERE family_id=?
                """, browser.family);
        api.expect(logout(browser), 401);
        assertThat(revoked(browser)).isFalse();
    }

    @Test
    void retryAfterTimedOutWriteThatActuallyLandsClosesTheFamily() throws Exception {
        var pause = REDIS.execInContainer("redis-cli", "CLIENT", "PAUSE", "6000", "WRITE");
        assertThat(pause.getStdout().trim()).isEqualTo("OK");
        try {
            api.expect(logout(browser), 503);
            assertThat(revoked(browser)).isFalse();
            assertThat(denialTtl()).isEqualTo(-2);
        } finally {
            REDIS.execInContainer("redis-cli", "CLIENT", "UNPAUSE");
        }
        Awaitility.await().atMost(Duration.ofSeconds(5)).until(() -> denialTtl() > 0);
        assertRecoveredLogout();
    }

    private void failLogoutAtCommit() throws Exception {
        jdbc.execute("""
                CREATE FUNCTION fail_logout() RETURNS trigger LANGUAGE plpgsql AS $$
                BEGIN RAISE EXCEPTION 'deferred logout failure' USING ERRCODE='23514'; END; $$
                """);
        jdbc.execute("""
                CREATE CONSTRAINT TRIGGER fail_logout AFTER UPDATE ON refresh_families
                DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION fail_logout()
                """);
        try {
            api.expect(logout(browser), 503);
        } finally {
            jdbc.execute("DROP TRIGGER fail_logout ON refresh_families");
            jdbc.execute("DROP FUNCTION fail_logout()");
        }
        assertThat(revoked(browser)).isFalse();
        assertThat(denialTtl()).isPositive();
    }

    private long denialTtl() throws Exception {
        var result = REDIS.execInContainer("redis-cli", "PTTL", "v1:auth:deny:" + browser.jti);
        return Long.parseLong(result.getStdout().trim());
    }

    private void assertRecoveredLogout() throws Exception {
        api.expect(api.me(browser.access), 401);
        api.expect(api.send(command("logout/other", browser.cookie, browser.csrf, AuthHttp.ORIGIN, browser.access)), 401);
        api.expect(api.send(command("logout", browser.cookie, browser.csrf, AuthHttp.ORIGIN, browser.access).GET()), 401);
        api.expect(api.send(command("refresh", browser.cookie, browser.csrf, AuthHttp.ORIGIN, browser.access)), 401);
        api.expect(api.profile("PATCH", "", browser.access, Map.of("displayName", "Blocked"), null), 401);
        assertThat(revoked(browser)).isFalse();
        var before = denialTtl();
        var response = logout(browser);
        assertThat(response.statusCode()).isEqualTo(204);
        assertThat(response.body().isEmpty()).isTrue();
        var cookies = response.headers().allValues("Set-Cookie");
        assertThat(cookies.size()).isOne();
        assertThat(cookies.getFirst().startsWith("refresh_token=;")).isTrue();
        assertThat(cookies.getFirst().contains("Max-Age=0")).isTrue();
        assertThat(revoked(browser)).isTrue();
        assertThat(denialTtl()).isBetween(1L, before + 100);
        api.expect(api.me(browser.access), 401);
        api.expect(refresh(browser), 401);
        api.expect(logout(browser), 401);
    }
}
