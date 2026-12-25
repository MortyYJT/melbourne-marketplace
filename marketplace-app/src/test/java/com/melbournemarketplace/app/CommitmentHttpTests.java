package com.melbournemarketplace.app;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Executors;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class CommitmentHttpTests extends AppInfrastructure {
    @LocalServerPort int port;
    @Autowired ObjectMapper json;
    @Autowired JdbcTemplate jdbc;
    @Autowired TransactionTemplate transactions;
    private AuthHttp api;
    private UUID owner;
    private String token;

    @BeforeEach
    void setUp() throws Exception {
        api = new AuthHttp(port, json);
        owner = UUID.fromString(api.register().required("userId").asText());
        token = api.expect(api.login(), 200).required("accessToken").asText();
    }

    private String put(String channel) throws Exception {
        var value = UUID.randomUUID().toString();
        var result = api.profile("PUT", "/contacts/" + channel, token, Map.of("value", value), null);
        assertThat(result.statusCode()).isEqualTo(204);
        return value;
    }

    private HttpResponse<String> delete(String channel) throws Exception {
        return api.profile("DELETE", "/contacts/" + channel, token, null, null);
    }

    private void removed(String channel) throws Exception {
        var response = delete(channel);
        assertThat(response.statusCode()).isEqualTo(204);
        assertThat(response.body().isEmpty()).isTrue();
    }

    private void blocked(String channel) throws Exception {
        var response = delete(channel);
        var error = api.expect(response, 409);
        assertThat(error.required("code").asText()).isEqualTo("LAST_CONTACT_REQUIRED");
        assertThat(response.body().contains(owner.toString())).isFalse();
        for (var value : jdbc.queryForList("SELECT contact_value FROM user_contacts WHERE user_id=?",
                String.class, owner)) {
            assertThat(response.body().contains(value)).isFalse();
        }
    }

    @Test
    void blankInsertCannotCoverTheLastChannelOrReplaceItsValue() throws Exception {
        var original = put("EMAIL");
        seed(true, "RESERVED", "WECHAT", "EMAIL");
        var before = history();
        for (String blank : List.of("\u00a0\u00a0", "\u2007", "\u202f", "\u0085", "\t\u3000\u00a0\n\u2007\u202f ")) {
            api.expect(api.profile("PUT", "/contacts/WECHAT", token, Map.of("value", blank), null), 422);
            api.expect(api.profile("PUT", "/contacts/EMAIL", token, Map.of("value", blank), null), 422);
            blocked("EMAIL");
            assertThat(channels()).containsExactly("EMAIL");
            assertThat(jdbc.queryForObject("""
                    SELECT contact_value=? FROM user_contacts WHERE user_id=? AND channel='EMAIL'
                    """, Boolean.class, original, owner)).isTrue();
        }
        assertThat(history()).isEqualTo(before);
    }

    @Test
    void deletionChecksEveryTradeAndOnlyChannelsWithCurrentValues() throws Exception {
        put("PHONE");
        put("WECHAT");
        put("WHATSAPP");
        put("EMAIL");
        seed(true, "PENDING_CONFIRMATION", "PHONE", "WECHAT");
        seed(false, "RESERVED", "WECHAT", "WHATSAPP");
        removed("WHATSAPP");
        blocked("WECHAT");
        put("WHATSAPP");
        removed("WECHAT");
        blocked("PHONE");
        blocked("WHATSAPP");
        removed("EMAIL");
        assertThat(channels()).containsExactly("PHONE", "WHATSAPP");
    }

    @Test
    void neitherTheCounterpartGrantNorAWithdrawnGrantCanCoverTheOwner() throws Exception {
        put("WECHAT");
        put("PHONE");
        var trade = seed(true, "RESERVED", "WECHAT", "PHONE");
        jdbc.update("""
                INSERT INTO trade_contact_grants(trade_id,owner_id,channel)
                SELECT id,buyer_id,'PHONE' FROM trades WHERE id=?
                """, trade);
        jdbc.update("DELETE FROM trade_contact_grants WHERE trade_id=? AND owner_id=? AND channel='PHONE'",
                trade, owner);
        var before = history();
        removed("PHONE");
        put("PHONE");
        blocked("WECHAT");
        assertThat(history()).isEqualTo(before);
    }

    @Test
    void onlyTheSellerIsCommittedBeforeConfirmation() throws Exception {
        put("PHONE");
        seed(false, "PENDING_CONFIRMATION", "PHONE");
        removed("PHONE");
        put("PHONE");
        seed(true, "PENDING_CONFIRMATION", "PHONE");
        blocked("PHONE");
    }

    @Test
    void aPendingCompletionProtectsBothParticipantsWhileItsClockIsLive() throws Exception {
        put("WECHAT");
        seed(false, "PENDING_COMPLETION", "WECHAT");
        blocked("WECHAT");
        put("PHONE");
        seed(true, "PENDING_COMPLETION", "PHONE");
        blocked("PHONE");
    }

    @Test
    void staleRowsAndTerminalTradesDoNotPreventRemovalOrExtendOldGrants() throws Exception {
        put("WECHAT");
        for (String stage : List.of("LATE_RESERVATION", "LATE_COMPLETION", "CANCELLED", "CLOSED",
                "EXPIRED", "COMPLETED", "OLD_COMPLETION")) {
            seed(true, stage, "WECHAT");
        }
        var before = history();
        assertThat(before.size()).isEqualTo(7);
        removed("WECHAT");
        assertThat(channels()).isEmpty();
        removed("WECHAT");
        put("WECHAT");
        var latest = put("WECHAT");
        put("PHONE");
        assertThat(jdbc.queryForObject("SELECT contact_value=? FROM user_contacts WHERE user_id=? AND channel='WECHAT'",
                Boolean.class, latest, owner)).isTrue();
        assertThat(history()).isEqualTo(before);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM idempotency_keys WHERE user_id=?",
                Integer.class, owner)).isZero();
    }

    @Test
    void anonymousOrForgedOwnerCannotRemoveAnotherUsersChannel() throws Exception {
        put("PHONE");
        api.expect(api.profile("DELETE", "/contacts/PHONE", null, null, owner), 401);
        api.expect(delete("BAD"), 400);
        var other = new AuthHttp(port, json);
        other.register();
        var otherToken = other.expect(other.login(), 200).required("accessToken").asText();
        var attempted = other.profile("DELETE", "/contacts/PHONE", otherToken, null, owner);
        assertThat(attempted.statusCode()).isEqualTo(204);
        assertThat(channels()).containsExactly("PHONE");
    }

    @Test
    void bothDeletesWaitForTheUserThenRecheckInsteadOfLockingTheTrade() throws Exception {
        put("WECHAT");
        put("PHONE");
        var trade = seed(true, "RESERVED", "WECHAT", "PHONE");
        try (var executor = Executors.newVirtualThreadPerTaskExecutor();
             var blocker = jdbc.getDataSource().getConnection();
             var tradeOwner = jdbc.getDataSource().getConnection()) {
            blocker.setAutoCommit(false);
            tradeOwner.setAutoCommit(false);
            try (var lock = blocker.prepareStatement("SELECT id FROM users WHERE id=? FOR UPDATE");
                 var hold = tradeOwner.prepareStatement("SELECT id FROM trades WHERE id=? FOR UPDATE")) {
                lock.setObject(1, owner);
                lock.executeQuery().close();
                hold.setObject(1, trade);
                hold.executeQuery().close();
                var first = executor.submit(() -> delete("WECHAT"));
                var second = executor.submit(() -> delete("PHONE"));
                Awaitility.await().atMost(Duration.ofSeconds(5)).until(() ->
                        first.isDone() || second.isDone() || waitingForUser() == 2);
                assertThat(waitingForUser()).isEqualTo(2);
                blocker.commit();
                // The trade remains locked until after both HTTP requests finish.
                var codes = List.of(first.get().statusCode(), second.get().statusCode());
                assertThat(codes).containsExactlyInAnyOrder(204, 409);
                tradeOwner.commit();
            }
        }
        assertThat(channels().size()).isOne();
    }

    private int waitingForUser() {
        return jdbc.queryForObject("""
                SELECT count(*) FROM pg_stat_activity WHERE datname=current_database()
                   AND wait_event_type='Lock' AND query LIKE '%FROM users%FOR UPDATE%'
                """, Integer.class);
    }

    private List<String> channels() {
        return jdbc.queryForList("SELECT channel FROM user_contacts WHERE user_id=? ORDER BY channel",
                String.class, owner);
    }

    private List<Map<String, Object>> history() {
        return jdbc.queryForList("""
                SELECT g.trade_id,g.channel,g.granted_at,t.completed_at,t.ended_at,t.status,t.version
                FROM trade_contact_grants g JOIN trades t ON g.trade_id=t.id
                WHERE owner_id=? ORDER BY g.trade_id,g.channel
                """, owner);
    }

    private UUID seed(boolean selling, String stage, String... grants) {
        var other = UUID.randomUUID();
        var seller = selling ? owner : other;
        var buyer = selling ? other : owner;
        var listing = UUID.randomUUID();
        var offer = UUID.randomUUID();
        var trade = UUID.randomUUID();
        transactions.executeWithoutResult(tx -> {
            jdbc.update("INSERT INTO users(id,email,display_name,password_hash) VALUES (?,?,'Other','test')",
                    other, other + "@example.invalid");
            jdbc.update("""
                    INSERT INTO listings(id,seller_id,status,active_trade_id,remaining_us,published_at)
                    VALUES (?,?,'RESERVED',?,3600000000,now()-interval '15 days')
                    """, listing, seller, trade);
            jdbc.update("INSERT INTO listing_versions(listing_id,version_no) VALUES (?,1)", listing);
            jdbc.update("""
                    INSERT INTO offers(id,listing_id,listing_version_no,buyer_id,seller_id,status,expires_at)
                    VALUES (?,?,1,?,?,'ACCEPTED',now()+interval '1 day')
                    """, offer, listing, buyer, seller);
            jdbc.update("""
                    INSERT INTO offer_rounds(offer_id,actor_id,round_no,action,amount_cents,expires_at)
                    VALUES (?,?,1,'SUBMIT',1200,now()+interval '1 day')
                    """, offer, buyer);
            jdbc.update("""
                    INSERT INTO trades(id,listing_id,listing_version_no,offer_id,accepted_round,buyer_id,seller_id,
                                       amount_cents,status,created_at,reservation_due_at)
                    VALUES (?,?,1,?,1,?,?,1200,'PENDING_CONFIRMATION',now()-interval '12 days',now()+interval '1 hour')
                    """, trade, listing, offer, buyer, seller);
            setStage(trade, stage);
            for (String channel : grants) {
                jdbc.update("INSERT INTO trade_contact_grants(trade_id,owner_id,channel) VALUES (?,?,?)",
                        trade, owner, channel);
            }
        });
        return trade;
    }

    private void setStage(UUID trade, String stage) {
        if (stage.equals("PENDING_CONFIRMATION")) return;
        if (stage.equals("LATE_RESERVATION") || stage.equals("EXPIRED")) {
            jdbc.update("UPDATE trades SET reservation_due_at=now() WHERE id=?", trade);
        } else if (!stage.equals("CANCELLED")) {
            jdbc.update("UPDATE trades SET status='RESERVED', reserved_at=created_at+interval '1 hour' WHERE id=?", trade);
            if (stage.equals("RESERVED")) return;
            int days = switch (stage) {
                case "OLD_COMPLETION" -> 9;
                case "COMPLETED" -> 3;
                case "PENDING_COMPLETION" -> 1;
                case "LATE_COMPLETION", "CLOSED" -> 7;
                default -> throw new IllegalArgumentException(stage);
            };
            jdbc.update("""
                    UPDATE trades SET status='PENDING_COMPLETION',buyer_confirmed_at=now()-?*interval '1 day',
                        completion_due_at=now()+(7-?)*interval '1 day' WHERE id=?
                    """, days, days, trade);
        }
        switch (stage) {
            case "COMPLETED", "OLD_COMPLETION" -> {
                jdbc.update("""
                        UPDATE trades SET status='COMPLETED',seller_confirmed_at=buyer_confirmed_at+interval '1 day',
                            completed_at=buyer_confirmed_at+interval '1 day',ended_at=buyer_confirmed_at+interval '1 day',
                            contact_until=buyer_confirmed_at+interval '1 day'+interval '168 hours'
                        WHERE id=?
                        """, trade);
                jdbc.update("""
                        UPDATE listings SET active_trade_id=NULL,remaining_us=NULL,status='SOLD',sale_source='TRADE'
                        WHERE active_trade_id=?
                        """, trade);
            }
            case "EXPIRED", "CANCELLED", "CLOSED" -> {
                jdbc.update("UPDATE trades SET status=?, ended_at=now(), end_reason='Test' WHERE id=?", stage, trade);
                jdbc.update("""
                        UPDATE listings SET active_trade_id=NULL,remaining_us=NULL,status='OFFLINE',offline_reason='Test'
                        WHERE active_trade_id=?
                        """, trade);
            }
        }
    }
}
