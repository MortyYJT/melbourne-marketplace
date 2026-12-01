package com.melbournemarketplace.listing;

import org.junit.jupiter.api.Test;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

import static org.springframework.test.web.client.match.MockRestRequestMatchers.*;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

class TradeClientConfigurationTests {
    @Test
    void tradeConfigurationDoesNotLeakUrlOrInternalTokenIntoOtherClients() {
        var shared = RestClient.builder().baseUrl("http://unrelated.test");
        new TradeClientConfiguration().tradeApi(shared, "http://trade.test", "test-only-internal-token");
        var server = MockRestServiceServer.bindTo(shared).build();
        server.expect(requestTo("http://unrelated.test/probe"))
                .andExpect(headerDoesNotExist("X-Internal-Token")).andRespond(withSuccess());
        shared.build().get().uri("/probe").retrieve().toBodilessEntity();
        server.verify();
    }
}
