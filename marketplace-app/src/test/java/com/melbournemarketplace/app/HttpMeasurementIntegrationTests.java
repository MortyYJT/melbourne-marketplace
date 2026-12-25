package com.melbournemarketplace.app;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.http.HttpRequest;
import java.util.Map;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class HttpMeasurementIntegrationTests extends ReservationHttpSupport {
    @Autowired HttpMeasurements measurements;

    private Map<String, Long> counts() {
        return measurements.snapshot().stream().collect(Collectors.toMap(
                sample -> sample.route() + "/" + sample.outcome(), HttpMeasurements.Sample::count));
    }

    @Test
    void correlationAndOneAttemptPerDispatchSurviveDenialsHandledErrorsAndReplay() throws Exception {
        var before = counts();
        var denied = api.me(null);
        api.expect(denied, 401);
        assertThat(denied.headers().firstValue(CorrelationIdFilter.HEADER)).contains("auth-test");
        assertThat(denied.headers().firstValue("WWW-Authenticate")).contains("Bearer");
        var url = "http://localhost:" + port + "/api/v1/";
        api.expect(api.send(HttpRequest.newBuilder(URI.create(url + "listings/" + listing))), 404);
        api.expect(api.send(HttpRequest.newBuilder(URI.create(url + "search/listings?limit=0"))), 400);
        var token = fresh();
        var confirmed = api.expect(confirm(buyer, request("PHONE"), token), 200);
        assertThat(api.expect(confirm(buyer, request("PHONE"), token), 200)).isEqualTo(confirmed);
        assertThat(confirm(buyer, request("PHONE"), fresh()).statusCode()).isEqualTo(409);
        Map<String, Long> after = counts();
        for (int i = 0; i < 100 && delta(before, after) < 6; i++) {
            Thread.sleep(10);
            after = counts();
        }
        assertThat(delta(before, after)).isEqualTo(6);
        for (var expected : Map.of("UNMAPPED/DENIED", 1, "DETAIL/NOT_FOUND", 1, "SEARCH/VALIDATION", 1,
                "TRADE_WRITE/SUCCESS", 2, "TRADE_WRITE/CONFLICT", 1).entrySet()) {
            var name = expected.getKey();
            assertThat(after.getOrDefault(name, 0L) - before.getOrDefault(name, 0L))
                    .as(name).isEqualTo(expected.getValue().longValue());
        }
    }

    private long delta(Map<String, Long> before, Map<String, Long> after) {
        return after.values().stream().mapToLong(Long::longValue).sum()
                - before.values().stream().mapToLong(Long::longValue).sum();
    }
}
