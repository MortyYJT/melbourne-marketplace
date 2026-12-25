package com.melbournemarketplace.app;

import com.melbournemarketplace.app.HttpMeasurements.Outcome;
import com.melbournemarketplace.app.HttpMeasurements.Route;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.HandlerMapping;

// After correlation, before security. Count the original synchronous dispatch only.
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 1)
final class HttpMeasurementFilter extends OncePerRequestFilter {
    private final HttpMeasurements measurements;

    HttpMeasurementFilter(HttpMeasurements measurements) {
        this.measurements = measurements;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        long start = System.nanoTime();
        boolean returned = false;
        try {
            chain.doFilter(request, response);
            returned = true;
        } finally {
            long duration = System.nanoTime() - start;
            try {
                var outcome = returned ? outcome(response.getStatus()) : Outcome.THROWN;
                measurements.record(route(request), outcome, duration);
            } catch (RuntimeException ignored) {
                // A failed observation must never mask a response or an exception in flight.
            }
        }
    }

    private Route route(HttpServletRequest request) {
        if (!(request.getAttribute(HandlerMapping.BEST_MATCHING_HANDLER_ATTRIBUTE) instanceof HandlerMethod handler)) {
            return Route.UNMAPPED;
        }
        var type = handler.getBeanType();
        var method = handler.getMethod();
        if (type == PublicListingController.class) return Route.SEARCH;
        if (type == ListingController.class && method.getName().equals("detail")) return Route.DETAIL;
        if (method.isAnnotationPresent(GetMapping.class)) return Route.OTHER_READ;
        if (type == TradeController.class || type == OfferController.class
                || (type == ListingController.class && method.getName().equals("submit"))) {
            return Route.TRADE_WRITE;
        }
        return Route.OTHER_WRITE;
    }

    private Outcome outcome(int status) {
        return switch (status) {
            case 400, 422 -> Outcome.VALIDATION;
            case 401, 403 -> Outcome.DENIED;
            case 404 -> Outcome.NOT_FOUND;
            case 409 -> Outcome.CONFLICT;
            case 429 -> Outcome.THROTTLED;
            case 503 -> Outcome.UNAVAILABLE;
            default -> switch (status / 100) {
                case 2 -> Outcome.SUCCESS;
                case 4 -> Outcome.CLIENT_ERROR;
                case 5 -> Outcome.SERVER_ERROR;
                default -> Outcome.OTHER;
            };
        };
    }
}
