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
        if (authentication instanceof JwtAuthenticationToken token) {
            try {
                if (redis.getBucket("v1:auth:deny:" + token.getToken().getId()).isExists()) {
                    errors.unauthorized(response);
                    return;
                }
            } catch (RedisException unavailable) {
                errors.unavailable(response);
                return;
            }
        }
        chain.doFilter(request, response);
    }
}
