package com.melbournemarketplace.gateway;

import com.melbournemarketplace.common.ErrorCode;

import org.springframework.cloud.gateway.config.HttpClientCustomizer;
import org.springframework.context.annotation.*;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.server.WebFilter;

import reactor.core.publisher.Mono;

import java.io.IOException;
import java.time.Duration;
import java.util.concurrent.TimeoutException;

@Configuration(proxyBeanMethods = false)
class GatewayBudgets {
    @Bean
    HttpClientCustomizer noProxyRetries() {
        return client -> client.disableRetry(true);
    }

    @Bean
    @Order(Ordered.HIGHEST_PRECEDENCE + 3)
    WebFilter apiBudget(GatewayProblems problems) {
        return (exchange, chain) -> {
            if (!exchange.getRequest().getPath().value().startsWith("/api/v1/"))
                return chain.filter(exchange);
            return chain.filter(exchange)
                    .timeout(Duration.ofSeconds(10))
                    .onErrorResume(
                            error ->
                                    error instanceof TimeoutException
                                            || error instanceof IOException
                                            || error
                                                    instanceof
                                                    io.netty.handler.timeout.TimeoutException
                                            || error instanceof ResponseStatusException status
                                                    && status.getStatusCode().value() == 504,
                            error ->
                                    exchange.getResponse().isCommitted()
                                            ? Mono.error(error)
                                            : problems.write(
                                                    exchange,
                                                    ErrorCode.UPSTREAM_UNAVAILABLE,
                                                    "Upstream is unavailable or the request time"
                                                        + " budget was exhausted."));
        };
    }
}
