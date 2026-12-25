package com.melbournemarketplace.app;

import static com.melbournemarketplace.app.ImmediateNotifications.Result.APPLIED;
import static com.melbournemarketplace.app.ImmediateNotifications.Result.DUPLICATE;
import static com.melbournemarketplace.app.ImmediateNotifications.Result.UNMATCHED;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.node.ObjectNode;
import java.sql.Timestamp;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class ImmediateNotificationsTests extends ReservationHttpSupport {
    @Autowired ImmediateNotifications notifications;

    private ObjectNode fact(UUID subject, String type) throws Exception {
        return fact(subject, type, 0);
    }

    private ObjectNode fact(UUID subject, String type, int offset) throws Exception {
        return (ObjectNode) json.readTree(jdbc.queryForObject("""
                SELECT jsonb_build_object('eventId',event_id,'aggregateId',aggregate_id,'aggregateType',aggregate_type,
                    'eventType',event_type,'aggregateVersion',aggregate_version,'schemaVersion',schema_version,
                    'occurredAt',occurred_at,'correlationId',correlation_id,'payload',payload)::text
                FROM outbox WHERE aggregate_id=? AND event_type=? ORDER BY event_id LIMIT 1 OFFSET ?
                """, String.class, subject, type, offset));
    }

    private ImmediateNotifications.Result deliver(ObjectNode event) throws Exception {
        return notifications.deliver(event.get("eventId").asText(), json.writeValueAsBytes(event));
    }

    private UUID id(ObjectNode event) {
        return UUID.fromString(event.get("eventId").asText());
    }

    private void untouched(UUID event) {
        assertThat(jdbc.queryForObject("""
                SELECT (SELECT count(*) FROM notifications WHERE event_id=?)
                     + (SELECT count(*) FROM inbox WHERE event_id=?)
                """, Integer.class, event, event)).isZero();
    }

    @Test
    void readsCommittedHistoryInReverseAfterTheOutboxAgesOut() throws Exception {
        api.expect(confirm(buyer, request("PHONE"), fresh()), 200);
        var confirmation = fact(trade, "ReservationConfirmed");
        var acceptance = fact(trade, "ReservationCreated");
        jdbc.update("DELETE FROM outbox WHERE event_id IN (?,?)", id(confirmation), id(acceptance));
        assertThat(deliver(confirmation)).isEqualTo(APPLIED);
        assertThat(deliver(acceptance)).isEqualTo(APPLIED);
        assertThat(deliver(acceptance)).isEqualTo(DUPLICATE);
        assertThat(jdbc.queryForList("""
                SELECT n.type FROM notifications n JOIN email_deliveries e ON n.id=e.notification_id
                JOIN inbox i ON i.event_id=n.event_id AND i.consumer='immediate-v1'
                WHERE n.subject_id=? AND e.status='PENDING' AND e.batch_key IS NULL
                  AND n.xmin=i.xmin AND n.xmin=e.xmin
                """, String.class, trade)).containsExactlyInAnyOrder("N08", "N10", "N10");
        assertThat(jdbc.queryForList("SELECT type FROM notifications WHERE subject_id=? AND user_id=?",
                String.class, trade, owner)).containsExactly("N10");
    }

    @Test
    void failedSecondRecipientRollsBackBothTasksAndTheInbox() throws Exception {
        api.expect(confirm(buyer, request("PHONE"), fresh()), 200);
        var event = fact(trade, "ReservationConfirmed");
        jdbc.execute("""
                CREATE FUNCTION fail_second_task() RETURNS trigger LANGUAGE plpgsql AS $$
                BEGIN
                    IF (SELECT count(*) FROM notifications WHERE event_id='%s')=2 THEN
                        RAISE EXCEPTION 'Second task failure' USING ERRCODE='23514';
                    END IF;
                    RETURN NEW;
                END $$;
                CREATE TRIGGER reject_task BEFORE INSERT ON email_deliveries
                FOR EACH ROW EXECUTE FUNCTION fail_second_task()
                """.formatted(id(event)));
        try {
            assertThatThrownBy(() -> deliver(event)).isInstanceOf(org.springframework.dao.DataIntegrityViolationException.class);
            untouched(id(event));
        } finally {
            jdbc.execute("DROP TRIGGER reject_task ON email_deliveries; DROP FUNCTION fail_second_task()");
        }
        assertThat(deliver(event)).isEqualTo(APPLIED);
        assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM notifications n JOIN email_deliveries e ON n.id=e.notification_id
                WHERE n.event_id=?
                """, Integer.class, id(event))).isEqualTo(2);
    }

    @Test
    void mismatchesLeaveTheRealSourceUsableAndReplaysPreserveReadAndDeliveryState() throws Exception {
        var offer = jdbc.queryForObject("SELECT offer_id FROM trades WHERE id=?", UUID.class, trade);
        var event = fact(offer, "OfferSubmitted");
        var wrong = event.deepCopy();
        wrong.withObject("/payload").put("recipientId", fresh());
        assertThat(deliver(wrong)).isEqualTo(UNMATCHED);
        assertThat(deliver(event.deepCopy().put("aggregateVersion", 2))).isEqualTo(UNMATCHED);
        assertThat(deliver(event.deepCopy().put("schemaVersion", 2))).isEqualTo(UNMATCHED);
        assertThat(deliver(event.deepCopy().put("extra", "invalid"))).isEqualTo(UNMATCHED);
        assertThat(notifications.deliver(fresh(), json.writeValueAsBytes(event))).isEqualTo(UNMATCHED);
        untouched(id(event));
        assertThat(deliver(event)).isEqualTo(APPLIED);
        var source = id(event);
        jdbc.update("UPDATE notifications SET read_at=clock_timestamp() WHERE event_id=?", source);
        jdbc.update("""
                UPDATE email_deliveries SET status='UNKNOWN',attempts=1
                WHERE notification_id IN (SELECT id FROM notifications WHERE event_id=?)
                """, source);
        var sql = """
                SELECT n.*,e.id task,e.status,e.attempts FROM notifications n JOIN email_deliveries e
                ON n.id=e.notification_id WHERE n.subject_id=? AND n.type='N01' AND n.user_id=?
                """;
        var original = jdbc.queryForMap(sql, offer, owner);
        assertThat(deliver(event.put("eventId", fresh()))).isEqualTo(DUPLICATE);
        assertThat(jdbc.queryForMap(sql, offer, owner)).isEqualTo(original);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM inbox WHERE consumer='immediate-v1' AND event_id=?",
                Integer.class, id(event))).isOne();
    }

    @Test
    void privateCancellationTextAndOtherConsumersAreOutsideTheFact() throws Exception {
        var reason = fresh();
        api.expect(call(access, "trades/" + trade + "/cancel", json.createObjectNode()
                .put("expectedTradeVersion", 1).put("reason", reason), fresh()), 200);
        var event = fact(trade, "ReservationEnded");
        var wrong = event.deepCopy();
        wrong.withObject("/payload").put("reason", "BUYER_DECLINED");
        assertThat(deliver(wrong)).isEqualTo(UNMATCHED);
        untouched(id(event));
        jdbc.update("INSERT INTO inbox(consumer,event_id) VALUES ('reminder-v1',?)", id(event));
        assertThat(deliver(event)).isEqualTo(APPLIED);
        assertThat(jdbc.queryForObject("""
                SELECT row_to_json(n)::text FROM notifications n JOIN trades t ON n.subject_id=t.id
                WHERE t.id=? AND n.user_id=t.buyer_id AND n.type='N13'
                """, String.class, trade)).doesNotContain(reason);
    }

    private UUID bid(UUID item) throws Exception {
        api.expect(command(item, "publish", 1, fresh()), 200);
        var offer = api.expect(send(buyer, item, "offers", json.createObjectNode()
                .put("amountCents", 100).put("expectedContentVersion", 1).toString(), fresh()), 201);
        return UUID.fromString(offer.get("offerId").asText());
    }

    @Test
    void retainedExpiryIdsCannotBeSwappedBetweenTheTwoRealParties(@Autowired OfferExpiry expiry) throws Exception {
        var offer = bid(draft(valid()));
        jdbc.update("UPDATE offers SET expires_at=created_at+interval '1 microsecond' WHERE id=?", offer);
        jdbc.update("UPDATE offer_rounds SET expires_at=occurred_at+interval '1 microsecond' WHERE offer_id=?", offer);
        var due = jdbc.queryForObject("SELECT expires_at FROM offers WHERE id=?", Timestamp.class, offer);
        assertThat(expiry.expireIfDue(offer, 1, due.toInstant(), "test")).isTrue();
        var first = fact(offer, "OfferEnded");
        var second = fact(offer, "OfferEnded", 1);
        assertThat(deliver(second.deepCopy().put("eventId", id(first).toString()))).isEqualTo(UNMATCHED);
        untouched(id(first));
        jdbc.update("DELETE FROM outbox WHERE aggregate_id=?", offer);
        for (var event : java.util.List.of(first, second)) {
            assertThat(deliver(event)).isEqualTo(APPLIED);
            assertThat(jdbc.queryForList("SELECT user_id FROM notifications WHERE event_id=? AND type='N07'",
                    UUID.class, id(event))).containsExactly(UUID.fromString(event.at("/payload/recipientId").asText()));
        }
    }

    @Test
    void aPreviousManualWithdrawalIsNotAnExpiredClockAfterRepublication() throws Exception {
        var item = draft(valid());
        var offer = bid(item);
        api.expect(command(item, "unpublish", 2, fresh()), 200);
        api.expect(command(item, "publish", 3, fresh()), 200);
        var closed = fact(offer, "OfferEnded");
        var withdrawn = fact(item, "ListingOfflined");
        jdbc.update("DELETE FROM outbox WHERE aggregate_id IN (?,?)", item, offer);
        var fake = withdrawn.deepCopy();
        fake.withObject("/payload").put("reason", "EXPIRED");
        assertThat(deliver(fake)).isEqualTo(UNMATCHED);
        assertThat(deliver(withdrawn)).isEqualTo(UNMATCHED);
        untouched(id(withdrawn));
        var wrong = closed.deepCopy();
        wrong.withObject("/payload").put("reason", "LISTING_EXPIRED");
        assertThat(deliver(wrong)).isEqualTo(UNMATCHED);
        untouched(id(closed));
        assertThat(deliver(closed)).isEqualTo(APPLIED);
        assertThat(jdbc.queryForObject("SELECT type FROM notifications WHERE event_id=?", String.class, id(closed)))
                .isEqualTo("N22");
    }

    @Test
    void aReleaseInsideTheReminderWindowKeepsTheOriginalClockEvidence() throws Exception {
        // The selected reservation has one hour left on the listing, below the three-day reminder lead.
        jdbc.update("UPDATE listings SET remaining_us=3600000000 WHERE id=?", listing);
        jdbc.update("""
                UPDATE reminder_jobs SET valid_until=t.created_at+interval '1 hour',due_at=t.created_at
                FROM trades t WHERE subject_id=t.listing_id AND t.id=?
                """, trade);
        api.expect(call(buyer, "trades/" + trade + "/decline", json.createObjectNode()
                .put("expectedTradeVersion", 1), fresh()), 200);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM reminder_jobs WHERE subject_id=? AND generation=4",
                Integer.class, listing)).isZero();
        api.expect(command(listing, "unpublish", 4, fresh()), 200);
        api.expect(command(listing, "publish", 5, fresh()), 200);
        var fake = fact(listing, "ListingOfflined");
        jdbc.update("DELETE FROM outbox WHERE aggregate_id=?", listing);
        fake.withObject("/payload").put("reason", "EXPIRED");
        assertThat(deliver(fake)).isEqualTo(UNMATCHED);
        untouched(id(fake));
    }
}
