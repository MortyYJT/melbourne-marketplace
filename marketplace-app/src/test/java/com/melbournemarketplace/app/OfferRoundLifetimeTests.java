package com.melbournemarketplace.app;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import java.net.URI;
import java.net.http.HttpRequest;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.annotation.DirtiesContext;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"marketplace.offers.round-lifetime=PT90.000001S",
                "spring.datasource.hikari.minimum-idle=1",
                "spring.datasource.hikari.maximum-pool-size=4"})
@DirtiesContext
class OfferRoundLifetimeTests extends ListingHttpSupport {
    private UUID offer;
    private JsonNode submission;

    @BeforeEach
    void submit() throws Exception {
        var item = draft(valid().put("priceMode", "NEGOTIABLE"));
        api.expect(command(item, "publish", 1, UUID.randomUUID().toString()), 200);
        var buyer = new AuthHttp(port, json);
        buyer.register();
        var token = buyer.expect(buyer.login(), 200).get("accessToken").asText();
        submission = api.expect(send(token, item, "offers",
                "{\"expectedContentVersion\":1,\"amountCents\":50}", key), 201);
        offer = UUID.fromString(submission.get("offerId").asText());
    }

    @Test
    void submissionStoresTheConfiguredDeadlineFromTheDatabaseInstant() {
        assertDeadline(1, submission);
    }

    @Test
    void counterUsesTheNewRoundInstantWithoutRewritingTheFirstRound() throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/api/v1/offers/" + offer + "/rounds"))
                .header("Authorization", "Bearer " + access).header("Idempotency-Key", UUID.randomUUID().toString())
                .header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString("""
                        {"expectedOfferVersion":1,"expectedRound":1,"action":"COUNTER","amountCents":80}
                        """));
        var counter = api.expect(api.send(request), 201);
        assertDeadline(2, counter);
        assertThat(jdbc.queryForObject("SELECT expires_at FROM offer_rounds WHERE offer_id=? AND round_no=1",
                Timestamp.class, offer).toInstant()).isEqualTo(Instant.parse(submission.get("expiresAt").asText()));
    }

    private void assertDeadline(int round, JsonNode response) {
        var start = jdbc.queryForObject("""
                SELECT r.occurred_at FROM offer_rounds r JOIN offers o ON o.id=r.offer_id
                JOIN outbox e ON e.aggregate_id=o.id AND e.aggregate_version=r.round_no
                JOIN idempotency_keys k ON k.resource_id=o.id AND k.status='COMPLETED'
                WHERE o.id=? AND o.current_round=r.round_no AND r.round_no=?
                  AND o.updated_at=r.occurred_at AND e.occurred_at=r.occurred_at
                  AND o.expires_at=r.expires_at AND (k.response_body->>'currentRound')::int=r.round_no
                  AND (k.response_body->>'expiresAt')::timestamptz=r.expires_at
                """, Timestamp.class, offer, round);
        assertThat(Instant.parse(response.get("expiresAt").asText()))
                .isEqualTo(start.toInstant().plusSeconds(90).plusNanos(1_000));
    }
}
