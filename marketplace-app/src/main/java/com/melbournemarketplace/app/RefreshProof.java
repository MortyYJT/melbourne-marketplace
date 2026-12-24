package com.melbournemarketplace.app;

import jakarta.servlet.http.HttpServletRequest;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Collections;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

@Component
final class RefreshProof {
    private final String origin;

    RefreshProof(@Value("${marketplace.auth.origin}") URI trusted) {
        if (!"https".equals(trusted.getScheme()) || trusted.getHost() == null || trusted.getUserInfo() != null
                || !trusted.getPath().isEmpty() || trusted.getQuery() != null || trusted.getFragment() != null) {
            throw new IllegalArgumentException("Expected one HTTPS origin without a path.");
        }
        origin = trusted.toString();
    }

    String verify(HttpServletRequest request) {
        String raw = null;
        if (request.getCookies() != null) {
            for (var cookie : request.getCookies()) {
                if (!cookie.getName().equals("refresh_token")) continue;
                if (raw != null) throw new ResponseStatusException(HttpStatus.UNAUTHORIZED);
                raw = cookie.getValue();
            }
        }
        if (raw == null || !raw.matches("[A-Za-z0-9_-]{43}")) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED);
        }
        if (!origin.equals(single(request, "Origin")) || !MessageDigest.isEqual(
                SessionTokens.csrf(raw).getBytes(StandardCharsets.UTF_8),
                single(request, "X-CSRF-Token").getBytes(StandardCharsets.UTF_8))) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        }
        return SessionTokens.digest(raw);
    }

    private String single(HttpServletRequest request, String name) {
        var values = Collections.list(request.getHeaders(name));
        if (values.size() != 1) throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        return values.getFirst();
    }
}
