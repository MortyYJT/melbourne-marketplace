package com.melbournemarketplace.app;

import static org.assertj.core.api.Assertions.assertThat;

import com.melbournemarketplace.common.NotificationGaps.Source;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.DataClassRowMapper;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class OfferEmailWindowTests extends ReservationHttpSupport {
    @Autowired ImmediateNotifications notifications;

    @Test
    void onlySubmissionsAndCountersWaitUntilTheNextUtcBoundary() throws Exception {
        var item = draft(valid().put("priceMode", "NEGOTIABLE"));
        api.expect(command(item, "publish", 1, fresh()), 200);
        var offer = api.expect(send(buyer, item, "offers",
                json.createObjectNode().put("amountCents", 55).put("expectedContentVersion", 1).toString(),
                fresh()), 201).get("offerId").asText();
        api.expect(call(access, "offers/" + offer + "/rounds", json.createObjectNode()
                .put("expectedOfferVersion", 1).put("expectedRound", 1).put("action", "COUNTER")
                .put("amountCents", 80), fresh()), 201);
        var events = jdbc.query("""
                SELECT event_id,event_type,schema_version,aggregate_id,aggregate_type,aggregate_version,
                       occurred_at,correlation_id,payload::text
                FROM outbox WHERE aggregate_id IN (?,?) AND event_type IN
                    ('OfferSubmitted','OfferRoundAdded','ReservationCreated')
                """, new DataClassRowMapper<>(Source.class), UUID.fromString(offer), trade);
        assertThat(events).hasSize(3);
        for (var event : events) {
            assertThat(notifications.deliver(event.eventId().toString(), event.envelope(json)))
                    .isEqualTo(ImmediateNotifications.Result.APPLIED);
        }
        assertThat(jdbc.queryForList("""
                SELECT n.type FROM notifications n JOIN email_deliveries d ON n.id=d.notification_id
                WHERE n.subject_id IN (?,?) AND d.batch_key IS NULL AND d.status='PENDING'
                AND CASE WHEN n.type='N08' THEN d.next_attempt_at BETWEEN n.created_at AND clock_timestamp()
                    ELSE d.next_attempt_at=date_bin(interval '120 seconds',n.created_at,timestamptz 'epoch')
                                           +interval '120 seconds' AND n.payload->>'listingId'=? END
                """, String.class, UUID.fromString(offer), trade, item.toString()))
                .containsExactlyInAnyOrder("N01", "N02", "N08");
    }
}
