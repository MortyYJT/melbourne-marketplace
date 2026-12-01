package com.melbournemarketplace.gateway;

import com.melbournemarketplace.common.ErrorCode;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.server.*;
import org.springframework.web.util.pattern.PathPattern;
import org.springframework.web.util.pattern.PathPatternParser;
import reactor.core.publisher.Mono;

@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 1)
class PrivatePathsWebFilter implements WebFilter {
    private static final PathPattern INTERNAL = PathPatternParser.defaultInstance.parse("/internal/**");
    private static final PathPattern JWKS = PathPatternParser.defaultInstance.parse("/.well-known/jwks.json");
    private final GatewayProblems problems;

    PrivatePathsWebFilter(GatewayProblems problems) { this.problems = problems; }

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, WebFilterChain chain) {
        var path = exchange.getRequest().getPath().pathWithinApplication();
        if (INTERNAL.matches(path) || JWKS.matches(path)) {
            return problems.write(exchange, ErrorCode.NOT_FOUND, "Resource not found.");
        }
        return chain.filter(exchange);
    }
}
