package com.melbournemarketplace.app;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Base64;
import java.util.UUID;
import org.springframework.http.ResponseCookie;
import org.springframework.security.oauth2.jose.jws.SignatureAlgorithm;
import org.springframework.security.oauth2.jwt.JwtClaimsSet;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;
import org.springframework.security.oauth2.jwt.JwsHeader;
import org.springframework.stereotype.Component;

@Component
final class SessionTokens {
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final Base64.Encoder BASE64 = Base64.getUrlEncoder().withoutPadding();
    private final JwtEncoder signer;

    SessionTokens(JwtEncoder signer) {
        this.signer = signer;
    }

    record Session(String accessToken, Instant expiresAt, String csrfToken) {}

    Session sign(UUID user, UUID family, String refresh) {
        var now = Instant.now().truncatedTo(ChronoUnit.SECONDS);
        var expires = now.plus(Duration.ofMinutes(15));
        var claims = JwtClaimsSet.builder().subject(user.toString()).claim("sid", family.toString())
                .id(UUID.randomUUID().toString()).issuedAt(now).expiresAt(expires).build();
        var header = JwsHeader.with(SignatureAlgorithm.RS256).build();
        var access = signer.encode(JwtEncoderParameters.from(header, claims));
        return new Session(access.getTokenValue(), expires, csrf(refresh));
    }

    static String randomRefresh() {
        var bytes = new byte[32];
        RANDOM.nextBytes(bytes);
        return BASE64.encodeToString(bytes);
    }

    static String digest(String value) {
        try {
            return BASE64.encodeToString(MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    static String csrf(String refresh) {
        // Separate the browser proof from the digest used for database lookup.
        return digest("csrf:" + refresh);
    }

    static ResponseCookie cookie(String refresh) {
        return ResponseCookie.from("refresh_token", refresh).path("/api/v1/auth")
                .secure(true).httpOnly(true).sameSite("Strict")
                .maxAge(refresh.isEmpty() ? Duration.ZERO : Duration.ofDays(14)).build();
    }
}
