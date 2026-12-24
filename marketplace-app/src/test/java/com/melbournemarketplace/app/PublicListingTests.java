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
class PublicListingTests extends ListingHttpSupport {
    private static final String BROWSE = "listings?";
    private static final String SEARCH = "search/listings?";
    private static final UUID ORIGIN = UUID.fromString("cb5eea5c-6b40-557e-a419-af0912b4e9f9");
    private static final UUID NEAR = UUID.fromString("23929ae1-a4fb-5984-821d-41fdf70c94c0");

    @Test
    void guestBrowseUsesInclusivePriceAndDistanceAndAnyDelivery() throws Exception {
        var here = publish("Laptop", "Campus", ORIGIN, 100, "PICKUP");
        var nearby = publish("银色笔记本电脑", "Study", NEAR, 200, "PUBLIC_MEETUP");
        publish("Desk", "Oak", NEAR, 200, "SELLER_DELIVERY");
        var query = "category=" + root + "&suburb=" + ORIGIN + "&radiusMeters=816&sort=DISTANCE"
                + "&minPriceCents=100&maxPriceCents=200&delivery=PUBLIC_MEETUP&delivery=PICKUP";
        var page = get(BROWSE + query, null, 200);
        assertThat(ids(page)).containsExactly(here, nearby);
        assertThat(page.at("/items/0/distanceMeters").intValue()).isZero();
        assertThat(page.at("/items/1/distanceMeters").intValue()).isEqualTo(816);
        assertThat(get(SEARCH + query, access, 200)).isEqualTo(page);
        assertThat(ids(get(SEARCH + query.replace("=816", "=815"), null, 200))).containsExactly(here);
        assertThat(ids(get(BROWSE + query.replace("=816", "=0"), null, 200))).containsExactly(here);
        var simple = get(SEARCH + "category=" + leaf + "&q=laptop", null, 200);
        assertThat(ids(simple)).containsExactlyInAnyOrder(here, nearby);
        for (var item : simple.get("items")) {
            assertThat(item.propertyStream().map(java.util.Map.Entry::getKey).toList()).containsExactlyInAnyOrder(
                    "listingId","status","title","priceMode","priceCents","appearance","suburbId",
                    "contentVersion","readVersion","publishedAt");
            assertThat(item.get("status").asText()).isEqualTo("AVAILABLE");
        }
    }

    @Test
    void searchBindsContinuationToFiltersAndRechecksPublicVisibilityForOwners() throws Exception {
        var title = publish("Amethyst", "Study", ORIGIN, 300, "PICKUP");
        var older = publish("Oak", "Amethyst", NEAR, 200, "PICKUP");
        var newer = publish("Desk", "Amethyst", ORIGIN, 100, "PICKUP");
        var query = SEARCH + "category=" + leaf + "&q=amethyst";
        var page = get(query + "&limit=1", null, 200);
        assertThat(ids(page)).containsExactly(title);
        var cursor = page.required("nextCursor").asText();
        assertThat(ids(get(query + "&cursor=" + cursor, access, 200))).containsExactly(newer, older);
        for (var changed : List.of("&sort=NEWEST","&minPriceCents=1","&maxPriceCents=500","&delivery=PICKUP",
                "&suburb=" + ORIGIN)) get(query + changed + "&cursor=" + cursor, null, 400);
        get(query.replace("amethyst","oak") + "&cursor=" + cursor, null, 400);
        get(query.replace(leaf.toString(),root.toString()) + "&cursor=" + cursor, null, 400);
        get(query + "&cursor=" + cursor + "A", null, 400);
        get(BROWSE + "category=" + leaf + "&q=amethyst&cursor=" + cursor, null, 400);
        assertThat(ids(get(query + "&sort=NEWEST", access, 200))).containsExactly(newer, older, title);
        assertThat(ids(get(query + "&sort=PRICE_ASC", null, 200))).containsExactly(newer, older, title);
        assertThat(ids(get(query + "&sort=PRICE_DESC", null, 200))).containsExactly(title, older, newer);
        api.expect(command(newer, "unpublish", 2, UUID.randomUUID().toString()), 200);
        assertThat(ids(get(query + "&cursor=" + cursor, access, 200))).containsExactly(older);
        jdbc.update("UPDATE listings SET published_at=now()-interval '1 day',expires_at=now() WHERE id=?", older);
        assertThat(ids(get(query + "&cursor=" + cursor, access, 200))).isEmpty();
    }

    @Test
    void bothRoutesRejectInvalidParametersAndNeverTurnPunctuationIntoBrowse() throws Exception {
        for (var path : List.of(BROWSE, SEARCH)) {
            for (var query : List.of("limit=0","limit=101","limit=1&limit=2","cursor=","cursor=oops",
                    "q=","q=%20","q=a&q=b","radiusMeters=0","sort=DISTANCE","sort=DESC",
                    "delivery=PICKUP,SELLER_DELIVERY","delivery=NONE","category=1","suburb=1",
                    "minPriceCents=-1","maxPriceCents=9007199254740992","minPriceCents=2&maxPriceCents=1",
                    "radiusMeters=1.0&suburb=" + ORIGIN,"seller=me")) {
                assertThat(get(path + query, null, 400).get("code").asText()).as(query).isEqualTo("BAD_REQUEST");
            }
            get(path, "invalid", 401);
            assertThat(ids(get(path + "q=%7C%21", null, 200))).isEmpty();
        }
    }

    private UUID publish(String title, String description, UUID target, long price, String delivery) throws Exception {
        var body = valid().put("title", title).put("description", description).put("suburbId", target.toString())
                .put("priceCents", price);
        body.putArray("deliveryModes").add(delivery);
        var id = draft(body);
        api.expect(command(id, "publish", 1, UUID.randomUUID().toString()), 200);
        // The test application has no object store. Unavailable thumbnails must be omitted.
        jdbc.update("UPDATE photos SET thumb_status='DELETED' WHERE id=?",
                UUID.fromString(body.at("/photoIds/0").asText()));
        return id;
    }

    private JsonNode get(String path, String token, int status) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/api/v1/" + path)).GET();
        if (token != null) request.header("Authorization", "Bearer " + token);
        var response = api.send(request);
        assertThat(response.headers().allValues("Set-Cookie")).isEmpty();
        assertThat(response.statusCode()).as(path.split("\\?")[0] + " request").isEqualTo(status);
        if (status == 200) assertThat(response.headers().firstValue("Cache-Control")).contains("no-store");
        return api.expect(response, status);
    }

    private List<UUID> ids(JsonNode page) {
        return page.required("items").valueStream().map(i -> UUID.fromString(i.required("listingId").asText())).toList();
    }
}
