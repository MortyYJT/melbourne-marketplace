package com.melbournemarketplace.common;

import java.sql.SQLTransientConnectionException;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.NestedExceptionUtils;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.method.annotation.HandlerMethodValidationException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.multipart.MultipartException;
import org.springframework.web.context.request.ServletWebRequest;
import org.springframework.web.context.request.WebRequest;
import org.springframework.web.servlet.mvc.method.annotation.ResponseEntityExceptionHandler;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

@RestControllerAdvice
public class CommonExceptionHandler extends ResponseEntityExceptionHandler {
    private static final Logger log = LoggerFactory.getLogger(CommonExceptionHandler.class);

    @ExceptionHandler(BusinessException.class)
    public ProblemDetail handleBusiness(BusinessException exception, HttpServletRequest request,
                                        HttpServletResponse response) {
        if (exception.errorCode() == ErrorCode.RATE_LIMITED) response.setHeader("Retry-After", "1");
        return Problems.create(exception.errorCode(), exception.getMessage(), request.getRequestURI());
    }

    /** A body that claims to be multipart but cannot be parsed is the client's fault: no stack trace, no 500. */
    @ExceptionHandler(MultipartException.class)
    public ProblemDetail handleMalformedMultipart(MultipartException exception, HttpServletRequest request) {
        return Problems.create(ErrorCode.VALIDATION_FAILED, "Request validation failed.", request.getRequestURI());
    }

    @Override
    protected ResponseEntity<Object> handleMethodArgumentNotValid(
            MethodArgumentNotValidException exception, HttpHeaders headers,
            HttpStatusCode status, WebRequest request) {
        var problem = problem(ErrorCode.VALIDATION_FAILED, "Request validation failed.", request);
        List<FieldError> errors = exception.getBindingResult().getFieldErrors().stream()
                .map(error -> new FieldError(error.getField(), error.getDefaultMessage()))
                .toList();
        problem.setProperty("fieldErrors", errors);
        return handleExceptionInternal(exception, problem, headers, status, request);
    }

    @Override
    protected ResponseEntity<Object> handleHandlerMethodValidationException(
            HandlerMethodValidationException exception, HttpHeaders headers,
            HttpStatusCode status, WebRequest request) {
        // Invalid return values are server bugs, not invalid client input.
        if (exception.isForReturnValue()) {
            return handleExceptionInternal(exception, null, headers, status, request);
        }
        var problem = problem(ErrorCode.VALIDATION_FAILED, "Request validation failed.", request);
        List<FieldError> errors = exception.getParameterValidationResults().stream()
                .flatMap(result -> result.getResolvableErrors().stream()
                        .map(error -> new FieldError(
                                result.getMethodParameter().getParameterName(), error.getDefaultMessage())))
                .toList();
        problem.setProperty("fieldErrors", errors);
        return handleExceptionInternal(exception, problem, headers, status, request);
    }

    @Override
    protected ResponseEntity<Object> handleExceptionInternal(
            Exception exception, Object body, HttpHeaders headers,
            HttpStatusCode status, WebRequest request) {
        ErrorCode code = switch (status.value()) {
            case 400 -> ErrorCode.VALIDATION_FAILED;
            case 401 -> ErrorCode.UNAUTHENTICATED;
            case 403 -> ErrorCode.FORBIDDEN;
            case 404 -> ErrorCode.NOT_FOUND;
            case 405 -> ErrorCode.METHOD_NOT_ALLOWED;
            case 406 -> ErrorCode.NOT_ACCEPTABLE;
            case 409 -> ErrorCode.CONFLICT;
            case 413 -> ErrorCode.PAYLOAD_TOO_LARGE;
            case 415 -> ErrorCode.UNSUPPORTED_MEDIA_TYPE;
            case 422 -> ErrorCode.UNPROCESSABLE_CONTENT;
            case 429 -> ErrorCode.RATE_LIMITED;
            case 503 -> ErrorCode.UPSTREAM_UNAVAILABLE;
            default -> ErrorCode.INTERNAL_ERROR;
        };
        String detail = switch (code) {
            case VALIDATION_FAILED -> "Request validation failed.";
            case UNAUTHENTICATED -> "Authentication is required.";
            case FORBIDDEN -> "Access is forbidden.";
            case NOT_FOUND -> "Resource not found.";
            case METHOD_NOT_ALLOWED -> "Request method is not supported.";
            case UNSUPPORTED_MEDIA_TYPE -> "Request media type is not supported.";
            case NOT_ACCEPTABLE -> "Requested response media type is not supported.";
            case PAYLOAD_TOO_LARGE -> "Request payload is too large.";
            case UNPROCESSABLE_CONTENT -> "Request content could not be processed.";
            case INTERNAL_ERROR -> "An unexpected error occurred.";
            default -> "Request could not be processed.";
        };
        var problem = problem(code, detail, request);
        // Keep only our explicitly constructed validation fields, never converter details.
        if (body instanceof ProblemDetail validation && validation.getProperties() != null
                && validation.getProperties().containsKey("fieldErrors")) {
            problem.setProperty("fieldErrors", validation.getProperties().get("fieldErrors"));
        }
        if (code.status().is5xxServerError()) {
            log.error("Unexpected request failure", exception);
        }
        return super.handleExceptionInternal(exception, problem, headers, code.status(), request);
    }

    @ExceptionHandler(Exception.class)
    public ProblemDetail handleUnexpected(Exception exception, HttpServletRequest request,
                                          HttpServletResponse response) {
        // Pool-acquire and statement timeouts mean the database is unavailable, not a server
        // bug: 503, one log line. They arrive wrapped (MyBatisSystemException ->
        // CannotGetJdbcConnectionException, CannotCreateTransactionException), so walk the chain.
        for (Throwable cause = exception; cause != null; cause = cause.getCause()) {
            if (cause instanceof SQLTransientConnectionException || cause instanceof QueryTimeoutException) {
                // MyBatis wraps the cause in a multi-line "### SQL" block; log the root message only.
                log.warn("Database unavailable ({}): {}", cause.getClass().getSimpleName(),
                        NestedExceptionUtils.getMostSpecificCause(cause).getMessage());
                response.setHeader("Retry-After", "1");
                return Problems.create(ErrorCode.UPSTREAM_UNAVAILABLE,
                        "Database is temporarily unavailable; retry shortly.", request.getRequestURI());
            }
        }
        log.error("Unexpected request failure", exception);
        return Problems.create(ErrorCode.INTERNAL_ERROR,
                "An unexpected error occurred.", request.getRequestURI());
    }

    private ProblemDetail problem(ErrorCode code, String detail, WebRequest request) {
        return Problems.create(code, detail,
                ((ServletWebRequest) request).getRequest().getRequestURI());
    }

    public record FieldError(String field, String message) {}
}
