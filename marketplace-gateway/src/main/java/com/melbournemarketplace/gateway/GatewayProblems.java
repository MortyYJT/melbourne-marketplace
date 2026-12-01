package com.melbournemarketplace.gateway;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.melbournemarketplace.common.ErrorCode;
import com.melbournemarketplace.common.Problems;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

@Component
class GatewayProblems {
    private final ObjectMapper mapper;

    GatewayProblems(ObjectMapper mapper) { this.mapper = mapper; }

    Mono<Void> write(ServerWebExchange exchange, ErrorCode code, String detail) {
        var problem = Problems.create(code, detail, exchange.getRequest().getPath().value(),
                exchange.getRequest().getHeaders().getFirst("X-Correlation-Id"));
        var response = exchange.getResponse();
        response.setStatusCode(code.status());
        response.getHeaders().setContentType(MediaType.APPLICATION_PROBLEM_JSON);
        if (code == ErrorCode.UNAUTHENTICATED) response.getHeaders().set("WWW-Authenticate", "Bearer");
        return Mono.fromCallable(() -> mapper.writeValueAsBytes(problem))
                .flatMap(bytes -> response.writeWith(Mono.just(response.bufferFactory().wrap(bytes))));
    }
}
