package com.melbournemarketplace.search;

import co.elastic.clients.elasticsearch._types.ElasticsearchException;

import com.melbournemarketplace.common.*;

import jakarta.servlet.http.HttpServletRequest;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

@RestControllerAdvice
class SearchErrors {
    @ExceptionHandler({
        java.io.IOException.class,
        ElasticsearchException.class,
        org.springframework.dao.DataAccessException.class
    })
    ResponseEntity<org.springframework.http.ProblemDetail> unavailable(
            Exception exception, HttpServletRequest request) {
        return ResponseEntity.status(503)
                .contentType(org.springframework.http.MediaType.APPLICATION_PROBLEM_JSON)
                .body(
                        Problems.create(
                                ErrorCode.UPSTREAM_UNAVAILABLE,
                                "Search backend is unavailable.",
                                request.getRequestURI()));
    }
}
