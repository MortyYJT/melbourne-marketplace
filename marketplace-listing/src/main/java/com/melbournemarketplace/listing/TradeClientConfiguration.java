package com.melbournemarketplace.listing;

import java.time.Duration;
import org.springframework.boot.autoconfigure.web.client.RestClientBuilderConfigurer;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.cloud.client.loadbalancer.LoadBalanced;
import org.springframework.context.annotation.*;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.support.RestClientAdapter;
import org.springframework.web.service.invoker.HttpServiceProxyFactory;

@Configuration(proxyBeanMethods = false)
class TradeClientConfiguration {
    @Bean @Profile("!discovery")
    RestClient.Builder directTradeBuilder(RestClientBuilderConfigurer configurer) { return configurer.configure(RestClient.builder()); }
    @Bean @Profile("discovery") @LoadBalanced
    RestClient.Builder discoveredTradeBuilder(RestClientBuilderConfigurer configurer) { return configurer.configure(RestClient.builder()); }
    @Bean
    TradeApi tradeApi(RestClient.Builder builder, @Value("${marketplace.services.trade-url}") String url,
                      @Value("${marketplace.internal-token}") String token) {
        var requests = new SimpleClientHttpRequestFactory();
        requests.setConnectTimeout(Duration.ofMillis(500));
        requests.setReadTimeout(Duration.ofMillis(1500));
        var client = builder.clone().baseUrl(url).requestFactory(requests).defaultHeader("X-Internal-Token", token)
                // The contract maps status codes to durable outcomes, including non-2xx responses.
                .defaultStatusHandler(status -> status.isError(), (request, response) -> {}).build();
        return HttpServiceProxyFactory.builderFor(RestClientAdapter.create(client)).build().createClient(TradeApi.class);
    }
}
