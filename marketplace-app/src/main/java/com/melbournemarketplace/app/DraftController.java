package com.melbournemarketplace.app;

import com.fasterxml.jackson.databind.JsonNode;
import com.melbournemarketplace.user.UserAccounts;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.util.Collections;
import java.util.Map;
import java.util.UUID;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.transaction.TransactionException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

@RestController
class DraftController {
    static final String PATH = "/api/v1/listings";
    private final DraftCreation creation;
    private final UserAccounts accounts;

    DraftController(DraftCreation creation, UserAccounts accounts) {
        this.creation = creation;
        this.accounts = accounts;
    }

    @PostMapping(PATH)
    @ResponseStatus(HttpStatus.CREATED)
    DraftCreation.Result create(@AuthenticationPrincipal Jwt access, HttpServletRequest request,
                                @RequestBody JsonNode body) {
        var keys = Collections.list(request.getHeaders("Idempotency-Key"));
        if (keys.size() != 1 || keys.getFirst().isBlank() || keys.getFirst().length() > 128) {
            throw DraftRequest.malformed();
        }
        var seller = UUID.fromString(access.getSubject());
        if (accounts.account(seller).isEmpty()) throw new ResponseStatusException(HttpStatus.UNAUTHORIZED);
        return creation.create(seller, keys.getFirst(), DraftRequest.parse(body));
    }

    @ExceptionHandler({HttpMessageNotReadableException.class, ResponseStatusException.class,
            DataAccessException.class, TransactionException.class, DraftCreation.Conflict.class})
    ResponseEntity<?> failure(Exception failure, HttpServletResponse response) {
        if (failure instanceof DraftCreation.Conflict conflict) {
            return error(response, 409, conflict.code, conflict.getMessage(), conflict.retryable);
        }
        if (failure instanceof DataAccessException || failure instanceof TransactionException) {
            return error(response, 503, "DEPENDENCY_UNAVAILABLE", "Retry with the original request key.", true);
        }
        if (failure instanceof ResponseStatusException status) {
            if (status.getStatusCode().value() == 422) {
                return error(response, 422, "VALIDATION_FAILED", "Invalid draft details.", false);
            }
            if (status.getStatusCode().value() == 401) {
                return error(response, 401, "UNAUTHENTICATED", "Valid credentials are required.", false);
            }
        }
        return error(response, 400, "BAD_REQUEST", "Invalid draft request.", false);
    }

    private ResponseEntity<?> error(HttpServletResponse response, int status, String code,
                                    String message, boolean retryable) {
        return ResponseEntity.status(status).body(Map.of("code", code, "message", message,
                "correlationId", response.getHeader(CorrelationIdFilter.HEADER), "retryable", retryable));
    }
}
