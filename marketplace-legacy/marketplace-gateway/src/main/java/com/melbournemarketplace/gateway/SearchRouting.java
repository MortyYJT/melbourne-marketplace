package com.melbournemarketplace.gateway;

import com.melbournemarketplace.common.ErrorCode;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.cloud.gateway.route.RouteLocator;
import org.springframework.cloud.gateway.route.builder.RouteLocatorBuilder;
import org.springframework.context.annotation.*;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpMethod;
import org.springframework.web.server.WebFilter;

import java.time.Duration;

@Configuration(proxyBeanMethods = false)
class SearchRouting {
    @Bean
    @Order(Ordered.HIGHEST_PRECEDENCE + 2)
    WebFilter disabledSearch(
            @Value("${marketplace.search.enabled:false}") boolean enabled,
            GatewayProblems problems) {
        return (exchange, chain) ->
                !enabled
                                && exchange.getRequest().getMethod() == HttpMethod.GET
                                && exchange.getRequest()
                                        .getPath()
                                        .value()
                                        .equals("/api/v1/search/listings")
                        ? problems.write(exchange, ErrorCode.NOT_FOUND, "Search is not configured.")
                        : chain.filter(exchange);
    }

    @Bean
    @ConditionalOnProperty(name = "marketplace.search.enabled", havingValue = "true")
    RouteLocator searchRoute(
            RouteLocatorBuilder routes,
            GatewayProblems problems,
            @Value("${marketplace.search.uri:http://localhost:8084}") String uri) {
        return routes.routes()
                .route(
                        "optional-search",
                        r ->
                                r.path("/api/v1/search/listings")
                                        .and()
                                        .method(HttpMethod.GET)
                                        .filters(
                                                filters ->
                                                        filters.filter(
                                                                (exchange, chain) ->
                                                                        chain.filter(exchange)
                                                                                .timeout(
                                                                                        Duration
                                                                                                .ofSeconds(
                                                                                                        1))
                                                                                .onErrorResume(
                                                                                        error ->
                                                                                                problems
                                                                                                        .write(
                                                                                                                exchange,
                                                                                                                ErrorCode
                                                                                                                        .UPSTREAM_UNAVAILABLE,
                                                                                                                "Search"
                                                                                                                    + " is unavailable."))))
                                        .metadata("connect-timeout", 250)
                                        .metadata("response-timeout", 750)
                                        .uri(uri))
                .build();
    }
}
