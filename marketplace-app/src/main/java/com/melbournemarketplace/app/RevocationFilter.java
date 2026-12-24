package com.melbournemarketplace.app;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import org.redisson.api.RedissonClient;
import org.redisson.client.RedisException;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.web.filter.OncePerRequestFilter;

final class RevocationFilter extends OncePerRequestFilter {
    static final String PREFIX = "v1:auth:deny:";
    private final RedissonClient redis;
    private final AuthenticationErrors errors;

    RevocationFilter(RedissonClient redis, AuthenticationErrors errors) {
        this.errors = errors;
        this.redis = redis;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws IOException, ServletException {
        var authentication = SecurityContextHolder.getContext().getAuthentication();
        try {
            if (authentication instanceof JwtAuthenticationToken token) {
                if (redis.getBucket(PREFIX + token.getToken().getId()).isExists()) {
                    errors.unauthorized(response);
                    return;
                }
            } else if (request.getServletPath().startsWith("/api/v1/auth/")) {
                // Do not issue credentials when the deny list cannot be checked.
                redis.getBucket(PREFIX + "probe").isExists();
            }
        } catch (RedisException unavailable) {
            errors.unavailable(response);
            return;
        }
        chain.doFilter(request, response);
    }
}
