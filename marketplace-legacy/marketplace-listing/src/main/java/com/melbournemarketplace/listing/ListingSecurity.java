package com.melbournemarketplace.listing;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.melbournemarketplace.common.ErrorCode;
import com.melbournemarketplace.common.Problems;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.servlet.util.matcher.PathPatternRequestMatcher;
import org.springframework.security.web.util.matcher.*;

@Configuration(proxyBeanMethods = false)
class ListingSecurity {
    @Bean
    SecurityFilterChain security(HttpSecurity http, ObjectMapper json) throws Exception {
        var paths = PathPatternRequestMatcher.withDefaults();
        var publicDetail = new AndRequestMatcher(paths.matcher(HttpMethod.GET, "/api/v1/listings/{id}"),
                new NegatedRequestMatcher(paths.matcher("/api/v1/listings/mine")));
        return http.csrf(AbstractHttpConfigurer::disable)
                .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .authorizeHttpRequests(routes -> routes
                        .requestMatchers(paths.matcher(HttpMethod.GET, "/api/v1/listings"), publicDetail).permitAll()
                        .requestMatchers("/actuator/prometheus", "/actuator/health", "/actuator/health/**", "/internal", "/internal/**").permitAll()
                        .anyRequest().authenticated())
                .exceptionHandling(errors -> errors
                        .authenticationEntryPoint((request, response, exception) -> problem(json, request, response, ErrorCode.UNAUTHENTICATED))
                        .accessDeniedHandler((request, response, exception) -> problem(json, request, response, ErrorCode.FORBIDDEN)))
                // Unlike auth refresh endpoints, listing reads must verify a supplied bearer.
                .oauth2ResourceServer(resource -> resource.jwt(jwt -> {}).authenticationEntryPoint(
                        (request, response, exception) -> problem(json, request, response, ErrorCode.UNAUTHENTICATED)))
                .build();
    }

    private void problem(ObjectMapper json, HttpServletRequest request, HttpServletResponse response, ErrorCode code)
            throws IOException {
        response.setStatus(code.status().value());
        response.setContentType(MediaType.APPLICATION_PROBLEM_JSON_VALUE);
        if (code == ErrorCode.UNAUTHENTICATED) response.setHeader("WWW-Authenticate", "Bearer");
        json.writeValue(response.getOutputStream(), Problems.create(code,
                code == ErrorCode.UNAUTHENTICATED ? "Authentication is required." : "Access is forbidden.", request.getRequestURI()));
    }
}
