package com.melbournemarketplace.gateway;

import com.melbournemarketplace.common.ErrorCode;
import com.melbournemarketplace.common.JwtValidation;
import io.netty.channel.ChannelOption;
import io.lettuce.core.RedisURI;
import io.lettuce.core.ClientOptions;
import io.lettuce.core.SocketOptions;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceClientConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import java.time.Duration;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.actuate.autoconfigure.health.ConditionalOnEnabledHealthIndicator;
import org.springframework.boot.actuate.data.redis.RedisReactiveHealthIndicator;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.client.reactive.ReactorClientHttpConnector;
import org.springframework.security.authentication.*;
import org.springframework.security.config.web.server.ServerHttpSecurity;
import org.springframework.security.oauth2.jose.jws.SignatureAlgorithm;
import org.springframework.security.oauth2.jwt.*;
import org.springframework.security.oauth2.server.resource.authentication.JwtReactiveAuthenticationManager;
import org.springframework.security.oauth2.server.resource.web.server.authentication.ServerBearerTokenAuthenticationConverter;
import org.springframework.security.web.server.SecurityWebFilterChain;
import org.springframework.security.web.server.firewall.ServerExchangeRejectedHandler;
import org.springframework.security.web.server.context.NoOpServerSecurityContextRepository;
import org.springframework.security.web.server.savedrequest.NoOpServerRequestCache;
import org.springframework.security.web.server.util.matcher.*;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.reactive.function.client.ClientResponse;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;
import reactor.netty.http.client.HttpClient;

@Configuration(proxyBeanMethods = false)
class GatewaySecurityConfiguration {
    @Bean @Primary
    LettuceConnectionFactory redisConnectionFactory(
            @Value("${marketplace.redis.address}") String address,
            @Value("${marketplace.redis.password:}") String password) {
        var uri = RedisURI.create(address);
        var server = new RedisStandaloneConfiguration(uri.getHost(), uri.getPort());
        if (!password.isEmpty()) server.setPassword(password);
        var client = LettuceClientConfiguration.builder().commandTimeout(Duration.ofSeconds(2))
                .clientOptions(ClientOptions.builder().requestQueueSize(256)
                        .disconnectedBehavior(ClientOptions.DisconnectedBehavior.REJECT_COMMANDS)
                        .socketOptions(SocketOptions.builder()
                        .connectTimeout(Duration.ofSeconds(1)).build()).build());
        return new LettuceConnectionFactory(server, client.build());
    }

    @Bean @Primary
    ReactiveStringRedisTemplate reactiveStringRedisTemplate(
            @org.springframework.beans.factory.annotation.Qualifier("redisConnectionFactory") LettuceConnectionFactory factory) {
        return new ReactiveStringRedisTemplate(factory);
    }

    // The optional limiter Redis must not turn healthy auth/proxy traffic into a failed readiness check.
    @Bean(name = "redisHealthContributor")
    @ConditionalOnEnabledHealthIndicator("redis")
    RedisReactiveHealthIndicator denylistHealth(
            @org.springframework.beans.factory.annotation.Qualifier("redisConnectionFactory") LettuceConnectionFactory factory) {
        return new RedisReactiveHealthIndicator(factory);
    }

    @Bean
    ReactiveJwtDecoder jwtDecoder(@Value("${marketplace.auth.jwk-set-uri}") String uri,
                                  @Value("${marketplace.auth.jwks-refresh-interval:30s}") Duration refreshInterval) {
        var transport = HttpClient.create().disableRetry(true).option(ChannelOption.CONNECT_TIMEOUT_MILLIS, 1000)
                .responseTimeout(Duration.ofSeconds(2));
        var client = WebClient.builder().clientConnector(new ReactorClientHttpConnector(transport)).build();
        // Cache one endpoint response, not attacker-controlled kid entries; concurrent misses share the fetch.
        var jwks = client.get().uri(uri).retrieve().bodyToMono(String.class)
                .cache(body -> refreshInterval, error -> Duration.ZERO, () -> Duration.ZERO);
        var cachedClient = WebClient.builder().exchangeFunction(request -> jwks.map(body ->
                // Each decoder fetch needs its own consumable response body.
                ClientResponse.create(HttpStatus.OK).header("Content-Type", MediaType.APPLICATION_JSON_VALUE)
                        .body(body).build())).build();
        var decoder = NimbusReactiveJwtDecoder.withJwkSetUri(uri).jwsAlgorithm(SignatureAlgorithm.RS256)
                .webClient(cachedClient).build();
        decoder.setClaimSetConverter(JwtValidation::claims);
        decoder.setJwtValidator(JwtValidation.validator());
        return token -> decoder.decode(token).onErrorMap(IllegalStateException.class,
                exception -> new JwtException("JWKS unavailable", exception));
    }

    @Bean
    ServerExchangeRejectedHandler rejectedPaths(GatewayProblems problems) {
        return (exchange, exception) ->
                problems.write(exchange, ErrorCode.VALIDATION_FAILED, "Request path is invalid.");
    }

    @Bean
    ReactiveAuthenticationManager authentication(ReactiveJwtDecoder decoder, ReactiveStringRedisTemplate redis) {
        var jwt = new JwtReactiveAuthenticationManager(decoder);
        return credentials -> jwt.authenticate(credentials).flatMap(authentication -> {
            Jwt token = (Jwt) authentication.getPrincipal();
            return redis.hasKey("auth:deny:" + token.getId()).flatMap(denied -> denied
                    ? Mono.error(new BadCredentialsException("Access token revoked."))
                    : Mono.just(authentication));
        }).onErrorMap(DataAccessException.class,
                exception -> new AuthenticationServiceException("Authentication store unavailable.", exception));
    }

    @Bean
    SecurityWebFilterChain gatewaySecurity(ServerHttpSecurity http,
                                          ReactiveAuthenticationManager authentication,
                                          GatewayProblems problems) {
        var profile = new AndServerWebExchangeMatcher(
                ServerWebExchangeMatchers.pathMatchers(HttpMethod.GET, "/api/v1/users/{id}"),
                new NegatedServerWebExchangeMatcher(ServerWebExchangeMatchers.pathMatchers("/api/v1/users/me")));
        var publicRequests = new OrServerWebExchangeMatcher(profile,
                ServerWebExchangeMatchers.pathMatchers(HttpMethod.POST, "/api/v1/auth/register",
                        "/api/v1/auth/login", "/api/v1/auth/refresh"),
                ServerWebExchangeMatchers.pathMatchers(HttpMethod.GET, "/api/v1/search/listings",
                        "/actuator/prometheus", "/api/v1/health",
                        "/actuator/health", "/actuator/health/**"));
        // Permit anonymous listing reads without bypassing bearer authentication when supplied.
        var listingReads = new OrServerWebExchangeMatcher(
                ServerWebExchangeMatchers.pathMatchers(HttpMethod.GET, "/api/v1/listings"),
                new AndServerWebExchangeMatcher(
                        ServerWebExchangeMatchers.pathMatchers(HttpMethod.GET, "/api/v1/listings/{id}"),
                        new NegatedServerWebExchangeMatcher(ServerWebExchangeMatchers.pathMatchers("/api/v1/listings/mine"))));
        var bearerTokens = new ServerBearerTokenAuthenticationConverter();
        return http.csrf(ServerHttpSecurity.CsrfSpec::disable)
                .httpBasic(ServerHttpSecurity.HttpBasicSpec::disable)
                .formLogin(ServerHttpSecurity.FormLoginSpec::disable)
                .securityContextRepository(NoOpServerSecurityContextRepository.getInstance())
                .requestCache(cache -> cache.requestCache(NoOpServerRequestCache.getInstance()))
                .authorizeExchange(routes -> routes.matchers(publicRequests, listingReads).permitAll().anyExchange().authenticated())
                .exceptionHandling(errors -> errors
                        .authenticationEntryPoint((exchange, exception) -> failure(problems, exchange, exception))
                        .accessDeniedHandler((exchange, exception) ->
                                problems.write(exchange, ErrorCode.FORBIDDEN, "Access is forbidden.")))
                .oauth2ResourceServer(resource -> resource
                        .bearerTokenConverter(exchange -> publicRequests.matches(exchange)
                                .flatMap(match -> match.isMatch() ? Mono.empty() : bearerTokens.convert(exchange)))
                        .jwt(jwt -> jwt.authenticationManager(authentication))
                        .authenticationEntryPoint((exchange, exception) -> failure(problems, exchange, exception))
                        .authenticationFailureHandler((filter, exception) ->
                                failure(problems, filter.getExchange(), exception)))
                .build();
    }

    private Mono<Void> failure(GatewayProblems problems, ServerWebExchange exchange,
                               org.springframework.security.core.AuthenticationException exception) {
        return exception instanceof AuthenticationServiceException
                ? problems.write(exchange, ErrorCode.UPSTREAM_UNAVAILABLE, "Authentication service unavailable.")
                : problems.write(exchange, ErrorCode.UNAUTHENTICATED, "Authentication is required.");
    }
}
