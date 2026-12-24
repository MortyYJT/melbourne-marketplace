package com.melbournemarketplace.common;

import org.springframework.http.HttpStatus;

public enum ErrorCode {
    VALIDATION_FAILED(HttpStatus.BAD_REQUEST),
    UNAUTHENTICATED(HttpStatus.UNAUTHORIZED),
    FORBIDDEN(HttpStatus.FORBIDDEN),
    NOT_FOUND(HttpStatus.NOT_FOUND),
    METHOD_NOT_ALLOWED(HttpStatus.METHOD_NOT_ALLOWED),
    NOT_ACCEPTABLE(HttpStatus.NOT_ACCEPTABLE),
    PAYLOAD_TOO_LARGE(HttpStatus.PAYLOAD_TOO_LARGE),
    UNPROCESSABLE_CONTENT(HttpStatus.UNPROCESSABLE_ENTITY),
    UNSUPPORTED_MEDIA_TYPE(HttpStatus.UNSUPPORTED_MEDIA_TYPE),
    CONFLICT(HttpStatus.CONFLICT),
    STATE_CONFLICT(HttpStatus.CONFLICT),
    VERSION_CONFLICT(HttpStatus.CONFLICT),
    LISTING_LOCKED(HttpStatus.CONFLICT),
    LISTING_SOLD(HttpStatus.CONFLICT),
    OFFER_ALREADY_OPEN(HttpStatus.CONFLICT),
    PAYMENT_DEADLINE_PASSED(HttpStatus.CONFLICT),
    IDEMPOTENCY_KEY_REUSED(HttpStatus.UNPROCESSABLE_ENTITY),
    REQUEST_IN_PROGRESS(HttpStatus.CONFLICT),
    PHOTO_QUOTA_EXCEEDED(HttpStatus.CONFLICT),
    PHOTO_STORAGE_FULL(HttpStatus.INSUFFICIENT_STORAGE),
    RATE_LIMITED(HttpStatus.TOO_MANY_REQUESTS),
    INTERNAL_ERROR(HttpStatus.INTERNAL_SERVER_ERROR),
    UPSTREAM_UNAVAILABLE(HttpStatus.SERVICE_UNAVAILABLE);

    private final HttpStatus status;

    ErrorCode(HttpStatus status) {
        this.status = status;
    }

    public String code() {
        return name();
    }

    public HttpStatus status() {
        return status;
    }
}
