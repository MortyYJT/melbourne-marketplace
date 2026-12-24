package com.melbournemarketplace.app;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.node.ObjectNode;
import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class TradeContactTests extends ReservationHttpSupport {
    @Test
    void selectionAllowsOnlySellerReplacementAndNoDisclosure() throws Exception {
        channel(access, "EMAIL");
        var original = lifecycle();
        for (var actor : List.of(access, buyer)) error(contacts(actor, null), 404, "NOT_FOUND", false);
        error(contacts(buyer, request("PHONE")), 403, "FORBIDDEN", false);
        replaced(access, request("EMAIL"));
        assertThat(lifecycle()).isEqualTo(original);
        assertThat(grants()).containsExactly("EMAIL");
        api.expect(confirm(buyer, request("PHONE"), key), 200);
        assertThat(types(buyer)).containsExactly("EMAIL");
        assertThat(types(access)).containsExactly("PHONE");
    }

    @Test
    void activeGrantsFollowValuesButReplacementOnlyTouchesTheOwnersChangedTypes() throws Exception {
        channel(access, "EMAIL");
        api.expect(confirm(buyer, request("PHONE"), key), 200);
        var original = lifecycle();
        var initial = grantTimes();
        replaced(access, current("EMAIL", "WECHAT"));
        var both = grantTimes();
        assertThat(both).containsAllEntriesOf(initial);
        replaced(access, current("WECHAT", "EMAIL"));
        assertThat(grantTimes()).isEqualTo(both);
        assertThat(types(buyer)).containsExactly("EMAIL", "WECHAT");
        assertThat(api.profile("DELETE", "/contacts/WECHAT", access, null, owner).statusCode()).isEqualTo(204);
        assertThat(types(buyer)).containsExactly("EMAIL");
        var value = fresh();
        assertThat(api.profile("PUT", "/contacts/WECHAT", access, Map.of("value", value), owner).statusCode())
                .isEqualTo(204);
        var body = api.expect(contacts(buyer, null), 200);
        assertThat(body.at("/1/value").asText().equals(value)).isTrue();
        assertThat(grantTimes()).isEqualTo(both);
        replaced(access, current("EMAIL"));
        assertThat(types(buyer)).containsExactly("EMAIL");
        assertThat(types(access)).containsExactly("PHONE");
        assertThat(lifecycle()).isEqualTo(original);
    }

    @Test
    void unauthorizedOrInvalidRequestsCannotReplaceEitherSet() throws Exception {
        api.expect(confirm(buyer, request("PHONE"), key), 200);
        var original = grantTimes();
        var stranger = register();
        for (var body : new ObjectNode[]{null, current("PHONE")}) {
            assertThat(contacts(null, body).statusCode()).isEqualTo(401);
            error(contacts(stranger, body), 404, "NOT_FOUND", false);
        }
        error(contacts(access, request("WECHAT")), 409, "STALE_VERSION", false);
        error(contacts(access, current("WECHAT").put("ownerId", fresh())), 400, "BAD_REQUEST", false);
        for (var bad : List.of(current(), current("WECHAT", "WECHAT"), current("WECHAT", "PHONE"), current("EMAIL"))) {
            error(contacts(access, bad), 422, "VALIDATION_FAILED", false);
        }
        assertThat(grantTimes()).isEqualTo(original);
        assertThat(grants()).containsExactly("WECHAT");
    }

    @Test
    void completionUsesItsOriginalClockEvenWhenTheLastValueReturns() throws Exception {
        api.expect(confirm(buyer, request("PHONE"), key), 200);
        complete(6);
        var original = lifecycle();
        assertThat(types(buyer)).containsExactly("WECHAT");
        assertThat(api.profile("DELETE", "/contacts/WECHAT", access, null, owner).statusCode()).isEqualTo(204);
        assertThat(types(buyer)).isEmpty();
        channel(access, "WECHAT");
        assertThat(types(buyer)).containsExactly("WECHAT");
        error(contacts(access, request("WECHAT").put("expectedTradeVersion", 4)), 409, "TRADE_NOT_ACTIVE", false);
        assertThat(lifecycle()).isEqualTo(original);
        complete(7);
        error(contacts(buyer, null), 404, "NOT_FOUND", false);
        error(contacts(access, null), 404, "NOT_FOUND", false);
    }

    // The completion commands are not available yet. Age only this test's completed trade.
    private void complete(int days) {
        jdbc.update("""
                UPDATE trades SET status='COMPLETED',version=4,created_at=now()-interval '10 days',
                  reservation_due_at=now()-interval '9 days 12 hours',reserved_at=now()-interval '237 hours',
                  buyer_confirmed_at=now()-interval '8 days',completion_due_at=now()-interval '1 day',
                  seller_confirmed_at=now()-?*interval '1 day',completed_at=now()-?*interval '1 day',
                  ended_at=now()-?*interval '1 day',contact_until=now()-?*interval '1 day'+interval '168 hours'
                WHERE id=?
                """, days, days, days, days, trade);
        jdbc.update("""
                UPDATE listings SET status='SOLD',sale_source='TRADE',remaining_us=NULL,active_trade_id=NULL WHERE id=?
                """, listing);
    }

    private List<String> grants() {
        return jdbc.queryForList("SELECT channel FROM trade_contact_grants WHERE trade_id=? AND owner_id=?",
                String.class, trade, owner);
    }

    private Map<String, Object> grantTimes() {
        return jdbc.queryForList("SELECT * FROM trade_contact_grants WHERE trade_id=?", trade).stream()
                .collect(Collectors.toMap(row -> row.get("owner_id") + ":" + row.get("channel"), row -> row.get("granted_at")));
    }

    private Map<String, Object> lifecycle() {
        return jdbc.queryForMap("SELECT * FROM trades WHERE id=?", trade);
    }

    private ObjectNode current(String... types) {
        return request(types).put("expectedTradeVersion", 2);
    }

    private List<String> types(String actor) throws Exception {
        return api.expect(contacts(actor, null), 200).valueStream().map(c -> c.required("channel").asText()).toList();
    }

    private void replaced(String actor, ObjectNode body) throws Exception {
        var result = contacts(actor, body);
        assertThat(result.statusCode()).isEqualTo(204);
        assertThat(result.body().isEmpty()).isTrue();
    }

    private HttpResponse<String> contacts(String actor, ObjectNode body) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/api/v1/trades/" + trade + "/contacts"))
                .header("X-User-Id", owner.toString());
        if (actor != null) request.header("Authorization", "Bearer " + actor);
        if (body != null) request.header("Content-Type", "application/json").PUT(HttpRequest.BodyPublishers.ofString(body.toString()));
        var response = api.send(request);
        assertThat(response.headers().firstValue("Cache-Control").orElse("")).contains("no-store");
        return response;
    }
}
