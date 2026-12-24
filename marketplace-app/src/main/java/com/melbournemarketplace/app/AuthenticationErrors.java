package com.melbournemarketplace.app;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.Map;
import org.springframework.http.MediaType;
import org.springframework.security.core.AuthenticationException;
import org.springframework.security.web.AuthenticationEntryPoint;
import org.springframework.stereotype.Component;

@Component
final class AuthenticationErrors implements AuthenticationEntryPoint {
    private final ObjectMapper json;

    AuthenticationErrors(ObjectMapper json) {
        this.json = json;
    }

    @Override
    public void commence(HttpServletRequest request, HttpServletResponse response, AuthenticationException failure)
            throws IOException {
        unauthorized(response);
    }

    void unauthorized(HttpServletResponse response) throws IOException {
        response.setHeader("WWW-Authenticate", "Bearer");
        write(response, 401, "UNAUTHENTICATED", "A valid access token is required.", false);
    }

    void unavailable(HttpServletResponse response) throws IOException {
        write(response, 503, "DEPENDENCY_UNAVAILABLE", "Authentication is temporarily unavailable.", true);
    }

    private void write(HttpServletResponse response, int status, String code, String message, boolean retryable)
            throws IOException {
        response.setStatus(status);
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        json.writeValue(response.getOutputStream(), Map.of("code", code, "message", message,
                "correlationId", response.getHeader(CorrelationIdFilter.HEADER), "retryable", retryable));
    }
}
