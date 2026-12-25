package com.melbournemarketplace.app;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import java.net.URI;
import java.net.http.HttpRequest;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class ListingDetailTests extends DraftHttpSupport {
    private record Viewer(UUID id, String token) {}

    private Viewer viewer() throws Exception {
        var client = new AuthHttp(port, json);
        var id = UUID.fromString(client.register().get("userId").asText());
        return new Viewer(id, client.expect(client.login(), 200).get("accessToken").asText());
    }

    private HttpRequest.Builder request(String path) {
        return HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/api/v1/listings/" + path))
                .header("X-User-Id", owner.toString());
    }

    private JsonNode get(UUID id, String token, int status) throws Exception {
        var request = request(id.toString());
        if (token != null) request.header("Authorization", "Bearer " + token);
        var response = api.send(request);
        var body = api.expect(response, status);
        assertThat(response.headers().allValues("Set-Cookie")).isEmpty();
        assertThat(response.headers().firstValue("Cache-Control").orElse("")).contains("no-store");
        if (status == 404) assertThat(body.get("code").asText()).isEqualTo("NOT_FOUND");
        return body;
    }

    private UUID draft() throws Exception {
        return UUID.fromString(created("{\"title\":\"Desk\",\"priceCents\":100}", key).get("listingId").asText());
    }

    @Test
    void privateDraftAndElapsedListingHaveNoGuestAccessAndReadingNeverSettlesExpiry() throws Exception {
        var id = draft();
        get(id, null, 404);
        get(UUID.randomUUID(), null, 404);
        var detail = get(id, access, 200);
        assertThat(detail.get("status").asText()).isEqualTo("DRAFT");
        assertThat(detail.has("cover") || detail.has("description") || detail.has("sellerRisk")).isFalse();
        assertThat(detail.get("allowedActions").toString()).contains("editListing").doesNotContain("renew");
        jdbc.update("""
                UPDATE listings SET status='AVAILABLE',published_at=now()-interval '1 day',
                    expires_at=now()+interval '1 day' WHERE id=?
                """, id);
        assertThat(get(id, null, 200).get("allowedActions").size()).isZero();
        get(id, "invalid", 401);
        for (var path : List.of("mine", id + "/photos", id + "/publish")) api.expect(api.send(request(path)), 401);
        jdbc.update("UPDATE listings SET expires_at=clock_timestamp() WHERE id=?", id);
        get(id, null, 404);
        var elapsed = get(id, access, 200);
        assertThat(elapsed.get("status").asText()).isEqualTo("OFFLINE");
        assertThat(elapsed.get("allowedActions").size()).isZero();
        assertThat(elapsed.has("expiresAt")).isFalse();
        assertThat(jdbc.queryForObject("""
                SELECT status='AVAILABLE' AND read_version=1 AND NOT EXISTS(SELECT FROM outbox WHERE aggregate_id=?)
                FROM listings WHERE id=?
                """, Boolean.class, id, id)).isTrue();
    }

    @Test
    void missingSigningConfigurationFailsOnlyAfterAuthorizationAndForUsableMedia() throws Exception {
        var photo = photo(owner);
        var id = UUID.fromString(created("{\"photoIds\":[\"" + photo + "\"]}", key).get("listingId").asText());
        get(id, null, 404);
        get(id, access, 503);
        jdbc.update("UPDATE photos SET image_status='DELETING',thumb_status='DELETED' WHERE id=?", photo);
        var result = get(id, access, 200);
        assertThat(result.has("cover")).isFalse();
        assertThat(result.path("images").size()).isZero();
    }

    private UUID offer(UUID listing, Viewer buyer, String state) {
        var offer = UUID.randomUUID();
        jdbc.update("""
                WITH entry AS (
                    INSERT INTO offers(id,listing_id,listing_version_no,buyer_id,seller_id,status,created_at,expires_at)
                    VALUES (?,?,(SELECT content_version FROM listings WHERE id=?),?,?,?,now()-interval '2 days',now()+interval '1 day') RETURNING *
                )
                INSERT INTO offer_rounds(offer_id,actor_id,round_no,action,amount_cents,expires_at)
                SELECT id,buyer_id,1,'SUBMIT',75,expires_at FROM entry
                """, offer, listing, listing, buyer.id(), owner, state);
        return offer;
    }

    private UUID reserve(UUID listing, Viewer selected) {
        var accepted = offer(listing, selected, "ACCEPTED");
        var trade = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO trades(id,listing_id,listing_version_no,offer_id,accepted_round,buyer_id,seller_id,
                                   amount_cents,status,created_at,reservation_due_at)
                VALUES (?,?,(SELECT content_version FROM listings WHERE id=?),?,1,?,?,75,'PENDING_CONFIRMATION',now()-interval '3 hours',now()+interval '1 hour')
                """, trade, listing, listing, accepted, selected.id(), owner);
        jdbc.update("""
                UPDATE listings SET status='RESERVED',active_trade_id=?,remaining_us=1000000,
                    published_at=now()-interval '3 days' WHERE id=?
                """, trade, listing);
        return trade;
    }

    @Test
    void frozenOfferMustStillBeLiveOnThisVersionAndTheActiveTradeMustStillBeValid() throws Exception {
        var id = draft();
        var buyer = viewer();
        var other = viewer();
        var trade = reserve(id, buyer);
        jdbc.update("INSERT INTO favorites(user_id,listing_id) VALUES (?,?)", other.id(), id);
        get(id, null, 404);
        get(id, other.token(), 404);
        var waiting = offer(id, other, "PENDING_SELLER");
        for (var token : List.of(access, buyer.token(), other.token())) {
            var result = get(id, token, 200);
            assertThat(result.get("priceCents").asInt()).isEqualTo(100);
            assertThat(result.get("status").asText()).isEqualTo("RESERVED");
            assertThat(result.toString()).doesNotContain("amountCents", "buyerId", "tradeId", "contacts", "offerId");
        }
        for (var state : List.of("WITHDRAWN", "EXPIRED", "CLOSED", "REJECTED")) {
            jdbc.update("UPDATE offers SET status=? WHERE id=?", state, waiting);
            get(id, other.token(), 404);
        }
        jdbc.update("UPDATE offers SET status='PENDING_BUYER',expires_at=now() WHERE id=?", waiting);
        get(id, other.token(), 404);
        jdbc.update("UPDATE offers SET expires_at=now()+interval '1 day' WHERE id=?", waiting);
        get(id, other.token(), 200);
        jdbc.update("UPDATE trades SET reservation_due_at=now() WHERE id=?", trade);
        get(id, buyer.token(), 404);
        get(id, other.token(), 404);
        jdbc.update("UPDATE trades SET status='RESERVED',reserved_at=now()-interval '2 hours' WHERE id=?", trade);
        get(id, buyer.token(), 200);
        jdbc.update("""
                UPDATE trades SET status='PENDING_COMPLETION',buyer_confirmed_at=now()-interval '1 hour',
                    completion_due_at=now()+interval '1 hour' WHERE id=?
                """, trade);
        get(id, other.token(), 200);
        jdbc.update("UPDATE trades SET completion_due_at=now() WHERE id=?", trade);
        get(id, buyer.token(), 404);
        get(id, other.token(), 404);
        get(id, access, 200);
    }

    @Test
    void onlyTheMatchingCompletedBuyerCanReadASoldListing() throws Exception {
        var id = draft();
        var buyer = viewer();
        var other = viewer();
        var trade = reserve(id, buyer);
        offer(id, other, "PENDING_SELLER");
        jdbc.update("""
                UPDATE trades SET status='COMPLETED',reserved_at=now()-interval '2 hours',
                    seller_confirmed_at=now()-interval '1 hour',buyer_confirmed_at=now(),
                    completion_due_at=now()+interval '1 day',completed_at=now(),ended_at=now(),
                    contact_until=now()+interval '168 hours' WHERE id=?
                """, trade);
        get(id, buyer.token(), 404);
        get(id, other.token(), 404);
        jdbc.update("""
                UPDATE listings SET status='SOLD',sale_source='TRADE',active_trade_id=NULL,remaining_us=NULL WHERE id=?
                """, id);
        get(id, null, 404);
        get(id, other.token(), 404);
        assertThat(get(id, buyer.token(), 200).get("priceCents").asInt()).isEqualTo(100);
        jdbc.update("UPDATE listings SET sale_source='MANUAL' WHERE id=?", id);
        get(id, buyer.token(), 404);
        get(id, access, 200);
        jdbc.update("INSERT INTO listing_versions(listing_id,version_no) VALUES (?,2)", id);
        jdbc.update("UPDATE listings SET sale_source='TRADE',content_version=2 WHERE id=?", id);
        get(id, buyer.token(), 404);
    }

    @Test
    void aPriorVersionOfferAndAnUnmatchedAcceptanceCannotAuthorizeCurrentImages() throws Exception {
        var id = draft();
        var waiting = viewer();
        var selected = viewer();
        offer(id, waiting, "PENDING_SELLER");
        jdbc.update("INSERT INTO listing_versions(listing_id,version_no) VALUES (?,2)", id);
        jdbc.update("UPDATE listings SET content_version=2,read_version=2 WHERE id=?", id);
        var trade = reserve(id, selected);
        get(id, waiting.token(), 404);
        get(id, selected.token(), 200);
        jdbc.update("UPDATE offers SET status='CLOSED' WHERE id=(SELECT offer_id FROM trades WHERE id=?)", trade);
        get(id, selected.token(), 404);
    }
}
