package com.melbournemarketplace.app;

import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import org.springframework.security.oauth2.core.DelegatingOAuth2TokenValidator;
import org.springframework.security.oauth2.core.OAuth2TokenValidator;
import org.springframework.security.oauth2.jwt.*;

final class JwtValidation {
    private static final MappedJwtClaimSetConverter CONVERTER =
            MappedJwtClaimSetConverter.withDefaults(Map.of());

    private JwtValidation() {}

    static Map<String, Object> claims(Map<String, Object> raw) {
        // Check the signed claims before Spring can coerce types or synthesize iat from exp.
        if (!(raw.get("sub") instanceof String) || !(raw.get("jti") instanceof String)
                || raw.get("iat") == null || raw.get("exp") == null) {
            throw new BadJwtException("Required JWT claims are missing or invalid.");
        }
        return CONVERTER.convert(raw);
    }

    static OAuth2TokenValidator<Jwt> validator() {
        var subject = new JwtClaimValidator<String>("sub",
                value -> value.matches("[0-9a-fA-F]{8}(-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}"));
        var id = new JwtClaimValidator<String>("jti", value -> !value.isBlank());
        var issued = new JwtClaimValidator<Instant>("iat", value -> !value.isAfter(Instant.now()));
        return new DelegatingOAuth2TokenValidator<>(new JwtTimestampValidator(Duration.ZERO), issued, subject, id);
    }
}
