package com.melbournemarketplace.user;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.melbournemarketplace.common.ErrorCode;
import com.melbournemarketplace.common.Problems;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.jwk.*;
import com.nimbusds.jose.jwk.source.ImmutableJWKSet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.security.KeyFactory;
import java.security.interfaces.RSAPrivateKey;
import java.security.interfaces.RSAPublicKey;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.X509EncodedKeySpec;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.Objects;
import org.redisson.Redisson;
import org.redisson.api.RedissonClient;
import org.redisson.config.Config;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.io.Resource;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.oauth2.core.DelegatingOAuth2TokenValidator;
import org.springframework.security.oauth2.jwt.*;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.servlet.util.matcher.PathPatternRequestMatcher;
import org.springframework.security.web.util.matcher.AndRequestMatcher;
import org.springframework.security.web.util.matcher.NegatedRequestMatcher;
import org.springframework.security.web.util.matcher.OrRequestMatcher;
import org.springframework.security.oauth2.server.resource.web.DefaultBearerTokenResolver;

@Configuration(proxyBeanMethods = false)
class AuthenticationConfiguration {
    @Bean Clock clock() { return Clock.systemUTC(); }
    @Bean PasswordEncoder passwordEncoder() { return new BCryptPasswordEncoder(10); }

    @Bean
    RSAKey signingKey(@Value("${marketplace.auth.private-key}") Resource privateKey,
                      @Value("${marketplace.auth.public-key}") Resource publicKey,
                      @Value("${marketplace.auth.key-id}") String keyId) throws Exception {
        var factory = KeyFactory.getInstance("RSA");
        var privateRsa = (RSAPrivateKey) factory.generatePrivate(new PKCS8EncodedKeySpec(pem(privateKey)));
        var publicRsa = (RSAPublicKey) factory.generatePublic(new X509EncodedKeySpec(pem(publicKey)));
        return new RSAKey.Builder(publicRsa).privateKey(privateRsa).keyID(keyId)
                .keyUse(KeyUse.SIGNATURE).algorithm(JWSAlgorithm.RS256).build();
    }

    @Bean
    JwtEncoder jwtEncoder(RSAKey key) {
        return new NimbusJwtEncoder(new ImmutableJWKSet<>(new JWKSet(key)));
    }

    @Bean
    JwtDecoder jwtDecoder(RSAKey key) throws Exception {
        var decoder = NimbusJwtDecoder.withPublicKey(key.toRSAPublicKey()).build();
        var claimConverter = MappedJwtClaimSetConverter.withDefaults(java.util.Map.of());
        decoder.setClaimSetConverter(raw -> {
            var converted = claimConverter.convert(raw);
            // Spring otherwise synthesizes a missing iat from exp, hiding a required-claim failure.
            if (raw.get("iat") == null) converted.remove("iat");
            return converted;
        });
        var subject = new JwtClaimValidator<String>("sub",
                value -> value != null && value.matches("[0-9a-fA-F]{8}(-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}"));
        var id = new JwtClaimValidator<String>("jti", value -> value != null && !value.isBlank());
        var issued = new JwtClaimValidator<Instant>("iat", Objects::nonNull);
        var expires = new JwtClaimValidator<Instant>("exp", Objects::nonNull);
        decoder.setJwtValidator(new DelegatingOAuth2TokenValidator<>(
                new JwtTimestampValidator(Duration.ZERO), subject, id, issued, expires));
        return decoder;
    }

    @Bean(destroyMethod = "shutdown")
    RedissonClient redisson(@Value("${marketplace.redis.address}") String address,
                            @Value("${marketplace.redis.password:}") String password) {
        var config = new Config();
        var server = config.useSingleServer().setAddress(address);
        if (!password.isEmpty()) server.setPassword(password);
        return Redisson.create(config);
    }

    @Bean
    SecurityFilterChain security(HttpSecurity http, ObjectMapper mapper) throws Exception {
        var paths = PathPatternRequestMatcher.withDefaults();
        var publicProfile = new AndRequestMatcher(
                paths.matcher(HttpMethod.GET, "/api/v1/users/{id}"),
                new NegatedRequestMatcher(paths.matcher("/api/v1/users/me")));
        var publicRequests = new OrRequestMatcher(
                paths.matcher(HttpMethod.POST, "/api/v1/auth/register"),
                paths.matcher(HttpMethod.POST, "/api/v1/auth/login"),
                paths.matcher(HttpMethod.POST, "/api/v1/auth/refresh"),
                publicProfile,
                paths.matcher(HttpMethod.GET, "/.well-known/jwks.json"),
                paths.matcher(HttpMethod.GET, "/actuator/health"),
                paths.matcher(HttpMethod.GET, "/actuator/health/**"),
                paths.matcher("/internal"), paths.matcher("/internal/**"));
        var bearerTokens = new DefaultBearerTokenResolver();
        return http.csrf(AbstractHttpConfigurer::disable)
                .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .authorizeHttpRequests(routes -> routes
                        .requestMatchers(publicRequests).permitAll()
                        .anyRequest().authenticated())
                .exceptionHandling(errors -> errors
                        .authenticationEntryPoint((request, response, exception) ->
                                securityProblem(mapper, request, response, ErrorCode.UNAUTHENTICATED))
                        .accessDeniedHandler((request, response, exception) ->
                                securityProblem(mapper, request, response, ErrorCode.FORBIDDEN)))
                // Public endpoints must ignore stale bearer headers, especially during refresh.
                .oauth2ResourceServer(resource -> resource
                        .bearerTokenResolver(request -> publicRequests.matches(request) ? null : bearerTokens.resolve(request))
                        .jwt(jwt -> {}).authenticationEntryPoint(
                        (request, response, exception) ->
                                securityProblem(mapper, request, response, ErrorCode.UNAUTHENTICATED)))
                .build();
    }

    private void securityProblem(ObjectMapper mapper, HttpServletRequest request,
                                 HttpServletResponse response, ErrorCode code) throws IOException {
        var problem = Problems.create(code, code == ErrorCode.UNAUTHENTICATED
                ? "Authentication is required." : "Access is forbidden.", request.getRequestURI());
        response.setStatus(code.status().value());
        response.setContentType(MediaType.APPLICATION_PROBLEM_JSON_VALUE);
        if (code == ErrorCode.UNAUTHENTICATED) response.setHeader("WWW-Authenticate", "Bearer");
        mapper.writeValue(response.getOutputStream(), problem);
    }

    private byte[] pem(Resource resource) throws IOException {
        try (var input = resource.getInputStream()) {
            String pem = new String(input.readAllBytes(), java.nio.charset.StandardCharsets.US_ASCII);
            return Base64.getMimeDecoder().decode(pem.replaceAll("-----[A-Z ]+-----", ""));
        }
    }
}
