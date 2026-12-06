package com.melbournemarketplace.listing;

import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.annotation.Bean;
import org.springframework.core.annotation.Order;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.servlet.function.RouterFunction;
import org.springframework.web.servlet.function.RouterFunctions;
import org.springframework.web.servlet.function.ServerResponse;

import java.util.UUID;

/**
 * Experiment-only Listing launcher for the HTTP cache comparison (T3HttpIT). It runs the real
 * ListingApplication with T3Support's counters and, for groups A/B, the test-only cache variants;
 * group E keeps the production ListingDetailCache. The extra /t3/write endpoint performs T3's
 * fixture write (metadata UPDATE plus the real after-commit cache hook) inside the service JVM,
 * because AVAILABLE metadata cannot be edited through the public API.
 *
 * <p>Endpoints is deliberately not annotated, so component scanning in other tests never picks it
 * up; it is registered only as an explicit source here.
 */
public final class T3HttpService {
    private T3HttpService() {}

    public static void main(String[] args) {
        new SpringApplicationBuilder(ListingApplication.class, T3Support.Config.class, Endpoints.class)
                .run(args);
    }

    static class Endpoints {
        @Bean
        @Order(0)
        SecurityFilterChain t3WriteSecurity(HttpSecurity http) throws Exception {
            return http.securityMatcher("/t3/**")
                    .csrf(AbstractHttpConfigurer::disable)
                    .authorizeHttpRequests(routes -> routes.anyRequest().permitAll())
                    .build();
        }

        @Bean
        RouterFunction<ServerResponse> t3Write(
                JdbcTemplate jdbc, PlatformTransactionManager transactions, ListingDetailCache cache) {
            var tx = new TransactionTemplate(transactions);
            return RouterFunctions.route()
                    .POST(
                            "/t3/write/{id}",
                            request -> {
                                var id = UUID.fromString(request.pathVariable("id"));
                                Long version =
                                        tx.execute(
                                                status -> {
                                                    long v =
                                                            jdbc.queryForObject(
                                                                    "UPDATE listings SET"
                                                                        + " title='r-'||(read_version+1)"
                                                                        + " WHERE id=? RETURNING"
                                                                        + " read_version",
                                                                    Long.class,
                                                                    id);
                                                    cache.evictAfterCommit(id, v);
                                                    return v;
                                                });
                                return ServerResponse.ok().body(Long.toString(version));
                            })
                    .build();
        }
    }
}
