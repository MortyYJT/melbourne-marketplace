package com.melbournemarketplace.app;

import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.source.ImmutableJWKSet;
import java.security.interfaces.RSAPrivateKey;
import java.security.interfaces.RSAPublicKey;
import org.redisson.Redisson;
import org.redisson.api.RedissonClient;
import org.redisson.config.Config;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.oauth2.jose.jws.SignatureAlgorithm;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.springframework.security.oauth2.jwt.NimbusJwtEncoder;
import org.springframework.security.oauth2.server.resource.web.authentication.BearerTokenAuthenticationFilter;
import org.springframework.security.web.SecurityFilterChain;

@Configuration(proxyBeanMethods = false)
class SecurityConfiguration {
    @Bean
    PasswordEncoder passwordEncoder() {
        return new BCryptPasswordEncoder();
    }

    @Bean
    JwtDecoder jwtDecoder(@Value("${marketplace.auth.public-key}") RSAPublicKey publicKey) {
        var decoder = NimbusJwtDecoder.withPublicKey(publicKey).signatureAlgorithm(SignatureAlgorithm.RS256).build();
        decoder.setClaimSetConverter(JwtValidation::claims);
        decoder.setJwtValidator(JwtValidation.validator());
        return decoder;
    }

    @Bean
    JwtEncoder jwtEncoder(@Value("${marketplace.auth.public-key}") RSAPublicKey publicKey,
                          @Value("${marketplace.auth.private-key}") RSAPrivateKey privateKey) {
        if (!publicKey.getModulus().equals(privateKey.getModulus()) || publicKey.getModulus().bitLength() < 2048) {
            throw new IllegalArgumentException("A matching RSA key pair of at least 2048 bits is required.");
        }
        var key = new RSAKey.Builder(publicKey).privateKey(privateKey).build();
        return new NimbusJwtEncoder(new ImmutableJWKSet<>(new JWKSet(key)));
    }

    @Bean(destroyMethod = "shutdown")
    RedissonClient authRedis(@Value("${marketplace.auth.redis-address}") String address,
                             @Value("${marketplace.auth.redis-password:}") String password) {
        var config = new Config();
        // Logout holds the family lock. Do not retry an ambiguous deny-list write under that lock.
        var server = config.useSingleServer().setAddress(address)
                .setConnectTimeout(1500).setTimeout(1500).setRetryAttempts(0);
        if (!password.isEmpty()) server.setPassword(password);
        return Redisson.create(config);
    }

    @Bean
    SecurityFilterChain security(HttpSecurity http, JwtDecoder decoder, RedissonClient authRedis,
                                 AuthenticationErrors errors, RefreshProof proof, SessionService sessions) throws Exception {
        return http.sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                // Bearer requests have no ambient credentials. Cookie operations check origin and token explicitly.
                .csrf(csrf -> csrf.disable())
                .requestCache(cache -> cache.disable())
                .logout(logout -> logout.disable())
                .authorizeHttpRequests(routes -> routes
                        .requestMatchers(HttpMethod.POST, "/api/v1/auth/register", "/api/v1/auth/login",
                                "/api/v1/auth/refresh").permitAll()
                        .requestMatchers(HttpMethod.GET, CatalogController.CATEGORIES,
                                CatalogController.SUBURBS, ListingController.DETAIL, ListingController.PATH,
                                PublicListingController.SEARCH).permitAll()
                        .anyRequest().authenticated())
                .exceptionHandling(handler -> handler.authenticationEntryPoint(errors))
                .oauth2ResourceServer(oauth -> oauth.authenticationEntryPoint(errors).jwt(jwt -> jwt.decoder(decoder)))
                .addFilterAfter(new RevocationFilter(authRedis, errors, proof, sessions),
                        BearerTokenAuthenticationFilter.class)
                .build();
    }
}
