package com.melbournemarketplace.user;

import com.melbournemarketplace.common.Ids;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.oauth2.jose.jws.SignatureAlgorithm;
import org.springframework.security.oauth2.jwt.*;
import org.springframework.stereotype.Component;

@Component
class TokenIssuer {
    record TokenPair(String accessToken, long accessTokenExpiresIn, String refreshToken, String tokenType) {}
    private final JwtEncoder encoder;
    private final Clock clock;
    private final String keyId;

    TokenIssuer(JwtEncoder encoder, Clock clock, @Value("${marketplace.auth.key-id}") String keyId) {
        this.encoder = encoder;
        this.clock = clock;
        this.keyId = keyId;
    }

    TokenPair issue(UUID userId, String refreshToken) {
        Instant now = clock.instant().truncatedTo(ChronoUnit.SECONDS);
        var claims = JwtClaimsSet.builder().subject(userId.toString()).id(Ids.newId().toString())
                .issuedAt(now).expiresAt(now.plusSeconds(900)).build();
        var header = JwsHeader.with(SignatureAlgorithm.RS256).keyId(keyId).build();
        String access = encoder.encode(JwtEncoderParameters.from(header, claims)).getTokenValue();
        return new TokenPair(access, 900, refreshToken, "Bearer");
    }
}
