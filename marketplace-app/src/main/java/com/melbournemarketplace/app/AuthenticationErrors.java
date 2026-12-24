package com.melbournemarketplace.app;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.Map;
import org.redisson.client.RedisException;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.MediaType;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.security.core.AuthenticationException;
import org.springframework.security.web.AuthenticationEntryPoint;
import org.springframework.transaction.TransactionException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.server.ResponseStatusException;

@RestControllerAdvice(assignableTypes = {AuthController.class, ProfileController.class, ContactController.class})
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
        write(response, 401, "UNAUTHENTICATED", "Valid credentials are required.", false);
    }

    @ExceptionHandler(ResponseStatusException.class)
    void failure(ResponseStatusException failure, HttpServletResponse response) throws IOException {
        switch (failure.getStatusCode().value()) {
            case 400 -> malformed(response);
            case 401 -> unauthorized(response);
            case 403 -> write(response, 403, "FORBIDDEN", "Request verification failed.", false);
            case 409 -> write(response, 409, "LAST_CONTACT_REQUIRED",
                    "Keep an authorized contact channel for each active trade.", false);
            case 422 -> write(response, 422, "VALIDATION_FAILED", "Invalid account details.", false);
            default -> throw failure;
        }
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    void malformed(HttpServletResponse response) throws IOException {
        write(response, 400, "BAD_REQUEST", "Invalid request body.", false);
    }

    @ExceptionHandler(DuplicateKeyException.class)
    void conflict(HttpServletResponse response) throws IOException {
        write(response, 409, "ACCOUNT_CONFLICT", "Account already exists.", false);
    }

    @ExceptionHandler({DataAccessException.class, TransactionException.class, RedisException.class})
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
