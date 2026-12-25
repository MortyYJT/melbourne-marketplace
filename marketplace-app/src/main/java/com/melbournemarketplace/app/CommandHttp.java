package com.melbournemarketplace.app;

import com.melbournemarketplace.listing.Jpeg;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.util.Collections;
import java.util.Map;
import java.util.Set;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.http.InvalidMediaTypeException;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.transaction.TransactionException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.server.ResponseStatusException;

@RestControllerAdvice(assignableTypes = {ListingController.class, OfferController.class, TradeController.class, PhotoController.class,
        CatalogController.class, RiskController.class, ListingPageController.class, PublicListingController.class,
        NotificationController.class})
final class CommandHttp {
    static int pageLimit(HttpServletRequest request) {
        return pageLimit(request, Set.of("limit", "cursor"));
    }

    static int pageLimit(HttpServletRequest request, Set<String> allowed) {
        var parameters = request.getParameterMap();
        if (!allowed.containsAll(parameters.keySet())
                || parameters.values().stream().anyMatch(values -> values.length != 1)) throw DraftRequest.malformed();
        var size = request.getParameter("limit");
        if (size != null && !size.matches("[1-9][0-9]?|100")) throw DraftRequest.malformed();
        return size == null ? 20 : Integer.parseInt(size);
    }

    static String requestKey(HttpServletRequest request) {
        var keys = Collections.list(request.getHeaders("Idempotency-Key"));
        if (keys.size() != 1 || keys.getFirst().isBlank() || keys.getFirst().length() > 128) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        }
        return keys.getFirst();
    }

    @ExceptionHandler({HttpMessageNotReadableException.class, InvalidMediaTypeException.class, Jpeg.Invalid.class,
            ResponseStatusException.class, DataAccessException.class, TransactionException.class, CommandClaims.Conflict.class})
    ResponseEntity<?> failure(Exception failure, HttpServletRequest request, HttpServletResponse response) {
        if (failure instanceof CommandClaims.Conflict conflict) {
            return error(response, 409, conflict.code, conflict.getMessage(), conflict.retryable);
        }
        if (failure instanceof DataAccessException || failure instanceof TransactionException) {
            var message = request.getMethod().equals("GET") || request.getMethod().equals("PUT")
                    || request.getServletPath().startsWith("/api/v1/favorites")
                    ? "Please retry later." : "Retry with the original request key.";
            return error(response, 503, "DEPENDENCY_UNAVAILABLE", message, true);
        }
        if (failure instanceof Jpeg.Invalid) {
            return error(response, 422, "VALIDATION_FAILED", "Invalid JPEG or image limits.", false);
        }
        if (failure instanceof ResponseStatusException status) {
            if (status.getStatusCode().value() == 429) {
                return error(response, 429, "RATE_LIMITED", "Too many concurrent listing reads.", true);
            }
            if (status.getStatusCode().value() == 403) {
                return error(response, 403, "FORBIDDEN", "This action is not allowed.", false);
            }
            if (status.getStatusCode().value() == 404) {
                String message = request.getServletPath().startsWith(NotificationController.PATH + "/")
                        ? "Notification not found." : "Listing not found.";
                return error(response, 404, "NOT_FOUND", message, false);
            }
            if (status.getStatusCode().value() == 422) {
                return error(response, 422, "VALIDATION_FAILED", "Invalid request data.", false);
            }
            if (status.getStatusCode().value() == 401) {
                return error(response, 401, "UNAUTHENTICATED", "Valid credentials are required.", false);
            }
        }
        return error(response, 400, "BAD_REQUEST", "Invalid request.", false);
    }

    private ResponseEntity<?> error(HttpServletResponse response, int status, String code,
                                    String message, boolean retryable) {
        return ResponseEntity.status(status).body(Map.of("code", code, "message", message,
                "correlationId", response.getHeader(CorrelationIdFilter.HEADER), "retryable", retryable));
    }
}
