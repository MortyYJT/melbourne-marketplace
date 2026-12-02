package com.melbournemarketplace.gateway;

import java.time.Duration;
import io.netty.channel.ChannelOption;
import reactor.netty.http.client.HttpClient;
import org.springframework.http.client.reactive.ReactorClientHttpConnector;
import java.util.Map;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Mono;

@RestController
public class PublicHealthController {

    private static final ServiceHealth DOWN = new ServiceHealth("DOWN");
    private final WebClient client;
    private final String userUrl;
    private final String listingUrl;
    private final String tradeUrl;

    public PublicHealthController(WebClient.Builder builder,
            @Value("${marketplace.health.user-url}") String userUrl,
            @Value("${marketplace.health.listing-url}") String listingUrl,
            @Value("${marketplace.health.trade-url}") String tradeUrl) {
        this.client = builder.clone().clientConnector(new ReactorClientHttpConnector(HttpClient.create()
                .disableRetry(true).option(ChannelOption.CONNECT_TIMEOUT_MILLIS, 250)
                .responseTimeout(Duration.ofMillis(750)))).build();
        this.userUrl = userUrl;
        this.listingUrl = listingUrl;
        this.tradeUrl = tradeUrl;
    }

    @GetMapping("/api/v1/health")
    public Mono<HealthResponse> health() {
        // Subscribe to all three probes together so a slow service costs at most one timeout.
        return Mono.zip(probe(userUrl), probe(listingUrl), probe(tradeUrl))
                .map(results -> {
                    Map<String, ServiceHealth> services = Map.of(
                            "user", results.getT1(), "listing", results.getT2(), "trade", results.getT3());
                    boolean allUp = services.values().stream().allMatch(service -> "UP".equals(service.status()));
                    return new HealthResponse(allUp ? "UP" : "DOWN", services);
                });
    }

    private Mono<ServiceHealth> probe(String baseUrl) {
        return client.get().uri(baseUrl + "/actuator/health").retrieve()
                .bodyToMono(ServiceHealth.class)
                .map(health -> "UP".equals(health.status()) ? health : DOWN)
                .defaultIfEmpty(DOWN)
                .timeout(Duration.ofSeconds(1))
                // A failed remote probe is an expected health result, not a failed public request.
                .onErrorReturn(DOWN);
    }

    public record ServiceHealth(String status) {
    }

    public record HealthResponse(String status, Map<String, ServiceHealth> services) {
    }
}
