package com.melbournemarketplace.app;

import jakarta.servlet.DispatcherType;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.Set;
import org.redisson.api.RedissonClient;
import org.redisson.client.RedisException;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpHeaders;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.transaction.TransactionException;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.server.ResponseStatusException;

final class RevocationFilter extends OncePerRequestFilter {
    static final String PREFIX = "v1:auth:deny:";
    private static final String LOGOUT = "/api/v1/auth/logout";
    private static final Set<String> AUTH_PATHS = Set.of(
            "/api/v1/auth/register", "/api/v1/auth/login", "/api/v1/auth/refresh", LOGOUT);
    private final RedissonClient redis;
    private final AuthenticationErrors errors;
    private final RefreshProof proof;
    private final SessionService sessions;

    RevocationFilter(RedissonClient redis, AuthenticationErrors errors, RefreshProof proof, SessionService sessions) {
        this.redis = redis;
        this.errors = errors;
        this.proof = proof;
        this.sessions = sessions;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws IOException, ServletException {
        var authentication = SecurityContextHolder.getContext().getAuthentication();
        try {
            if (authentication instanceof JwtAuthenticationToken token) {
                if (redis.getBucket(PREFIX + token.getToken().getId()).isExists()) {
                    // Never forward a denied principal to an application handler.
                    SecurityContextHolder.clearContext();
                    handleDenied(request, response, token.getToken());
                    return;
                }
            } else if (AUTH_PATHS.contains(request.getServletPath())) {
                // Do not issue credentials when the deny list cannot be checked.
                redis.getBucket(PREFIX + "probe").isExists();
            }
        } catch (RedisException | DataAccessException | TransactionException unavailable) {
            errors.unavailable(response);
            return;
        }
        chain.doFilter(request, response);
    }

    private void handleDenied(HttpServletRequest request, HttpServletResponse response, Jwt access) throws IOException {
        if (request.getDispatcherType() != DispatcherType.REQUEST || !"POST".equals(request.getMethod())
                || !LOGOUT.equals(request.getServletPath())
                || !request.getRequestURI().equals(request.getContextPath() + LOGOUT)) {
            errors.unauthorized(response);
            return;
        }
        String digest;
        try {
            digest = proof.verify(request);
        } catch (ResponseStatusException invalidProof) {
            errors.unauthorized(response);
            return;
        }
        if (!sessions.retryLogout(digest, access)) {
            errors.unauthorized(response);
            return;
        }
        response.setStatus(HttpServletResponse.SC_NO_CONTENT);
        response.setHeader(HttpHeaders.SET_COOKIE, SessionTokens.cookie("").toString());
    }
}
