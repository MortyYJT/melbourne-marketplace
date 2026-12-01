package com.melbournemarketplace.listing;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.melbournemarketplace.common.BusinessException;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.TreeMap;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.stream.Stream;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.melbournemarketplace.common.Ids;
import java.util.Map;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest
@AutoConfigureMockMvc
class ListingCrudTests extends ListingInfrastructureTest {
    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @Autowired JdbcTemplate jdbc;

    @Test
    void createUsesOwnerAndKeyReplayInsteadOfCreatingTwice() throws Exception {
        UUID owner = Ids.newId();
        UUID key = UUID.randomUUID();
        String body = payload("Desk", 12500, "Carlton");
        var first = mvc.perform(post("/api/v1/listings").with(jwt().jwt(token -> token.subject(owner.toString())))
                        .header("Idempotency-Key", key).contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isCreated()).andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.sellerId").value(owner.toString()))
                .andExpect(jsonPath("$.status").value("DRAFT"))
                .andExpect(jsonPath("$.contentVersion").value(1))
                .andExpect(jsonPath("$.tradabilityVersion").value(0)).andReturn();
        String id = json.readTree(first.getResponse().getContentAsString()).path("id").asText();
        assertThat(UUID.fromString(id).version()).isEqualTo(7);
        mvc.perform(post("/api/v1/listings").with(jwt().jwt(token -> token.subject(owner.toString())))
                        .header("Idempotency-Key", key).contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isCreated()).andExpect(content().json(first.getResponse().getContentAsString()));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM listings WHERE seller_id=?", Integer.class, owner)).isEqualTo(1);
    }

    JsonNode create(UUID owner, String title, long price, String suburb) throws Exception {
        return json.readTree(mvc.perform(post("/api/v1/listings")
                        .with(jwt().jwt(token -> token.subject(owner.toString())))
                        .header("Idempotency-Key", UUID.randomUUID()).contentType(MediaType.APPLICATION_JSON)
                        .content(payload(title, price, suburb))).andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString());
    }

    void project(String id, String state) {
        // Publish/Trade is M2-03; these fixtures represent confirmed projection facts.
        jdbc.update("UPDATE listings SET status=?, tradability_version=? WHERE id=?", state,
                state.equals("DRAFT") ? 0 : 1, UUID.fromString(id));
    }

    @Test
    void ownershipAndPublicVisibilityHoldForEveryProjectionState() throws Exception {
        UUID owner = Ids.newId(), other = Ids.newId();
        String id = create(owner, "Private desk", 500, "Visibility-" + owner).path("id").asText();
        for (String state : List.of("DRAFT", "OFFLINE", "AVAILABLE", "RESERVED", "SOLD")) {
            project(id, state);
            boolean visible = List.of("AVAILABLE", "RESERVED", "SOLD").contains(state);
            mvc.perform(get("/api/v1/listings/" + id)).andExpect(status().is(visible ? 200 : 404));
            mvc.perform(get("/api/v1/listings/" + id).with(jwt().jwt(token -> token.subject(owner.toString()))))
                    .andExpect(status().isOk()).andExpect(header().string("Cache-Control", "no-store"))
                    .andExpect(jsonPath("$.status").value(state)).andExpect(jsonPath("$.exactAddress").doesNotExist())
                    .andExpect(jsonPath("$.latitude").doesNotExist());
            mvc.perform(get("/api/v1/listings/" + id).with(jwt().jwt(token -> token.subject(other.toString()))))
                    .andExpect(status().is(visible ? 200 : 404));
            mvc.perform(patch("/api/v1/listings/" + id).with(jwt().jwt(token -> token.subject(other.toString())))
                            .contentType(MediaType.APPLICATION_JSON).content("{\"expectedContentVersion\":1,\"title\":\"forbidden\"}"))
                    .andExpect(status().is(visible ? 403 : 404));
            mvc.perform(delete("/api/v1/listings/" + id).param("expectedContentVersion", "1")
                            .with(jwt().jwt(token -> token.subject(other.toString()))))
                    .andExpect(status().is(visible ? 403 : 404));
        }
        mvc.perform(get("/api/v1/listings/mine")).andExpect(status().isUnauthorized());
        mvc.perform(post("/api/v1/listings").contentType(MediaType.APPLICATION_JSON)
                        .content(payload("Desk", 1, "Carlton"))).andExpect(status().isUnauthorized());
    }

    @Test
    void patchChecksVersionAndArchiveIsSoftAndRepeatable() throws Exception {
        UUID owner = Ids.newId();
        String id = create(owner, "Desk", 500, "Carlton").path("id").asText();
        mvc.perform(patch("/api/v1/listings/" + id).with(jwt().jwt(token -> token.subject(owner.toString())))
                        .contentType(MediaType.APPLICATION_JSON).content("{\"expectedContentVersion\":1,\"title\":\"Updated\",\"priceCents\":0,\"imageRefs\":[\"demo/new.jpg\"]}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.contentVersion").value(2))
                .andExpect(jsonPath("$.title").value("Updated")).andExpect(jsonPath("$.priceCents").value(0))
                .andExpect(jsonPath("$.description").value("Used desk"))
                .andExpect(jsonPath("$.imageRefs[0]").value("demo/new.jpg"));
        mvc.perform(patch("/api/v1/listings/" + id).with(jwt().jwt(token -> token.subject(owner.toString())))
                        .contentType(MediaType.APPLICATION_JSON).content("{\"expectedContentVersion\":1,\"title\":\"Stale\"}"))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("VERSION_CONFLICT"));
        mvc.perform(delete("/api/v1/listings/" + id).param("expectedContentVersion", "1")
                        .with(jwt().jwt(token -> token.subject(owner.toString()))))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("VERSION_CONFLICT"));
        for (int i = 0; i < 2; i++) {
            mvc.perform(delete("/api/v1/listings/" + id).param("expectedContentVersion", "2")
                            .with(jwt().jwt(token -> token.subject(owner.toString())))).andExpect(status().isNoContent());
        }
        mvc.perform(get("/api/v1/listings/" + id)).andExpect(status().isNotFound());
        mvc.perform(get("/api/v1/listings/" + id).with(jwt().jwt(token -> token.subject(owner.toString()))))
                .andExpect(status().isOk()).andExpect(jsonPath("$.archived").value(true))
                .andExpect(jsonPath("$.contentVersion").value(3));
        mvc.perform(get("/api/v1/listings/mine").with(jwt().jwt(token -> token.subject(owner.toString()))))
                .andExpect(status().isOk()).andExpect(jsonPath("$.totalElements").value(0));
        mvc.perform(get("/api/v1/listings/mine").param("includeArchived", "true")
                        .with(jwt().jwt(token -> token.subject(owner.toString()))))
                .andExpect(status().isOk()).andExpect(jsonPath("$.totalElements").value(1));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM listings WHERE id=?", Integer.class, UUID.fromString(id))).isEqualTo(1);
    }

    @Test
    void publicFiltersCombineAndOrderingHasDeterministicTies() throws Exception {
        UUID owner = Ids.newId();
        String area = "Area-" + owner;
        var prices = new HashMap<String, Long>();
        for (long price : new long[]{100, 100, 200, 300}) {
            String id = create(owner, "Desk", price, area).path("id").asText();
            project(id, "AVAILABLE");
            prices.put(id, price);
        }
        jdbc.update("UPDATE listings SET created_at='2026-01-01T00:00:00Z' WHERE seller_id=?", owner);
        var newest = prices.keySet().stream().sorted(Comparator.reverseOrder()).toList();
        var first = json.readTree(mvc.perform(get("/api/v1/listings").param("suburb", area.toUpperCase()).param("size", "2"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.totalElements").value(4))
                .andExpect(header().string("Cache-Control", "no-store")).andReturn().getResponse().getContentAsString());
        assertThat(first.path("items").get(0).path("id").asText()).isEqualTo(newest.get(0));
        assertThat(first.path("items").get(1).path("id").asText()).isEqualTo(newest.get(1));
        var second = json.readTree(mvc.perform(get("/api/v1/listings").param("suburb", area).param("size", "2").param("page", "1"))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
        assertThat(second.path("items").get(0).path("id").asText()).isEqualTo(newest.get(2));
        var ascending = prices.keySet().stream().sorted(Comparator.<String>comparingLong(prices::get)
                .thenComparing(Comparator.reverseOrder())).toList();
        var byPrice = json.readTree(mvc.perform(get("/api/v1/listings").param("suburb", area).param("sort", "PRICE_ASC"))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
        for (int i = 0; i < 4; i++) assertThat(byPrice.path("items").get(i).path("id").asText()).isEqualTo(ascending.get(i));
        mvc.perform(get("/api/v1/listings").param("suburb", area).param("sort", "PRICE_DESC").param("size", "1"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.items[0].priceCents").value(300));
        String extra = create(owner, "Not matching", 100, area).path("id").asText();
        project(extra, "AVAILABLE");
        jdbc.update("UPDATE listings SET category='electronics' WHERE id=?", UUID.fromString(extra));
        create(owner, "Hidden", 100, area);
        mvc.perform(get("/api/v1/listings").param("suburb", area).param("category", "furniture")
                        .param("condition", "GOOD").param("minPriceCents", "100").param("maxPriceCents", "200"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.totalElements").value(3));
        mvc.perform(get("/api/v1/listings/mine").with(jwt().jwt(token -> token.subject(owner.toString()))))
                .andExpect(status().isOk()).andExpect(jsonPath("$.totalElements").value(6));
    }

    @ParameterizedTest
    @MethodSource("invalidFields")
    void invalidCreateFieldsAreRejectedAtBoundary(String field, String value) throws Exception {
        var body = (ObjectNode) json.readTree(payload("Desk", 100, "Carlton"));
        body.set(field, json.readTree(value));
        mvc.perform(post("/api/v1/listings").with(jwt().jwt(token -> token.subject(Ids.newId().toString())))
                        .header("Idempotency-Key", UUID.randomUUID()).contentType(MediaType.APPLICATION_JSON).content(body.toString()))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("VALIDATION_FAILED"));
    }

    static Stream<Arguments> invalidFields() {
        return Stream.of(
                Arguments.of("title", "\" \""),
                Arguments.of("title", "123"),
                Arguments.of("title", "null"),
                Arguments.of("description", "true"),
                Arguments.of("priceCents", "-1"),
                Arguments.of("priceCents", "\"100\""),
                Arguments.of("priceCents", "12.5"),
                Arguments.of("priceCents", "9007199254740992"),
                Arguments.of("imageRefs", "[]"),
                Arguments.of("imageRefs", "[\"demo/a.jpg\",\"demo/a.jpg\"]"),
                Arguments.of("imageRefs", "[null]"),
                Arguments.of("imageRefs", "[\"https://example.test/a.jpg\"]"),
                Arguments.of("condition", "\"UNKNOWN\""),
                Arguments.of("condition", "0"),
                Arguments.of("exactAddress", "\"1 Private Street\""),
                Arguments.of("sellerId", "\"01950000-0000-7000-8000-000000000001\""),
                Arguments.of("status", "\"AVAILABLE\""));
    }

    @Test
    void queryAndPatchValidationRejectInvalidOrEmptyAssignments() throws Exception {
        UUID owner = Ids.newId();
        String id = create(owner, "Desk", 100, "Carlton").path("id").asText();
        for (String body : List.of("{}", "{\"expectedContentVersion\":1}", "{\"expectedContentVersion\":1,\"title\":null}",
                "{\"expectedContentVersion\":1,\"sellerId\":\"" + owner + "\"}")) {
            mvc.perform(patch("/api/v1/listings/" + id).with(jwt().jwt(token -> token.subject(owner.toString())))
                            .contentType(MediaType.APPLICATION_JSON).content(body)).andExpect(status().isBadRequest());
        }
        for (String query : List.of("size=101", "page=-1", "page=10001", "sort=invalid", "status=DRAFT", "minPriceCents=200&maxPriceCents=100")) {
            mvc.perform(get("/api/v1/listings?" + query)).andExpect(status().isBadRequest());
        }
        create(owner, "😀".repeat(120), 100, "Carlton");
        mvc.perform(post("/api/v1/listings").with(jwt().jwt(token -> token.subject(owner.toString())))
                        .header("Idempotency-Key", UUID.randomUUID()).contentType(MediaType.APPLICATION_JSON)
                        .content(payload("😀".repeat(121), 100, "Carlton"))).andExpect(status().isBadRequest());
        mvc.perform(post("/api/v1/listings").with(jwt().jwt(token -> token.subject(owner.toString())))
                        .contentType(MediaType.APPLICATION_JSON).content(payload("Desk", 100, "Carlton")))
                .andExpect(status().isBadRequest());
    }

    @Autowired CreateIdempotency idempotency;
    @Autowired ListingCreation creation;

    @Test
    void createHashIsCanonicalScopedAndReplaysOriginalResponseAfterEdits() throws Exception {
        UUID owner = Ids.newId(), key = UUID.randomUUID();
        String body = payload("Desk", 100, "Carlton");
        var original = mvc.perform(post("/api/v1/listings").with(jwt().jwt(token -> token.subject(owner.toString())))
                        .header("Idempotency-Key", key).contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString();
        String id = json.readTree(original).path("id").asText();
        mvc.perform(patch("/api/v1/listings/" + id).with(jwt().jwt(token -> token.subject(owner.toString())))
                        .contentType(MediaType.APPLICATION_JSON).content("{\"expectedContentVersion\":1,\"title\":\"Changed\"}"))
                .andExpect(status().isOk());
        var reordered = new TreeMap<String, Object>(Comparator.reverseOrder());
        reordered.putAll(json.readValue(body, new TypeReference<Map<String, Object>>() {}));
        mvc.perform(post("/api/v1/listings").with(jwt().jwt(token -> token.subject(owner.toString())))
                        .header("Idempotency-Key", key).contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(reordered)))
                .andExpect(status().isCreated()).andExpect(content().json(original));
        mvc.perform(post("/api/v1/listings").with(jwt().jwt(token -> token.subject(owner.toString())))
                        .header("Idempotency-Key", key).contentType(MediaType.APPLICATION_JSON).content(payload("Different", 100, "Carlton")))
                .andExpect(status().isUnprocessableEntity()).andExpect(jsonPath("$.code").value("IDEMPOTENCY_KEY_REUSED"));
        UUID other = Ids.newId();
        mvc.perform(post("/api/v1/listings").with(jwt().jwt(token -> token.subject(other.toString())))
                        .header("Idempotency-Key", key).contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isCreated());
        jdbc.update("UPDATE idempotency_keys SET created_at=clock_timestamp()-interval '25 hours',completed_at=clock_timestamp()-interval '25 hours' WHERE user_id=?", owner);
        var afterExpiry = mvc.perform(post("/api/v1/listings").with(jwt().jwt(token -> token.subject(owner.toString())))
                        .header("Idempotency-Key", key).contentType(MediaType.APPLICATION_JSON).content(payload("New intent", 200, "Carlton")))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString();
        assertThat(json.readTree(afterExpiry).path("id").asText()).isNotEqualTo(id);
    }

    @Test
    void activeAndExpiredCreateClaimsKeepOneIdAndFenceOldExecutions() throws Exception {
        UUID owner = Ids.newId(), key = UUID.randomUUID();
        String body = payload("Desk", 100, "Carlton");
        ListingInput input = json.readValue(body, ListingInput.class);
        String hash = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                .digest(json.writeValueAsBytes(input)));
        var first = idempotency.claim(owner, key, hash);
        mvc.perform(post("/api/v1/listings").with(jwt().jwt(token -> token.subject(owner.toString())))
                        .header("Idempotency-Key", key).contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("REQUEST_IN_PROGRESS"));
        jdbc.update("UPDATE idempotency_keys SET lease_until=clock_timestamp()-interval '1 second' WHERE user_id=?", owner);
        var retried = idempotency.claim(owner, key, hash);
        assertThat(retried.listingId()).isEqualTo(first.listingId());
        assertThatThrownBy(() -> creation.finish(first, input))
                .isInstanceOf(BusinessException.class)
                .hasMessage("Request must be retried with the same key.");
        assertThat(creation.finish(retried, input).id()).isEqualTo(first.listingId());
        assertThat(creation.finish(first, input).id()).isEqualTo(first.listingId());
        assertThat(jdbc.queryForObject("SELECT count(*) FROM listings WHERE seller_id=?", Integer.class, owner)).isEqualTo(1);
    }

    @Test
    void unfinishedAuthorityRowsBlockEditsAndArchivesEvenWithExpiredLease() throws Exception {
        UUID owner = Ids.newId();
        String id = create(owner, "Desk", 100, "Carlton").path("id").asText();
        for (String state : List.of("IN_PROGRESS", "UNCERTAIN")) {
            for (int seconds : new int[]{30, -30}) {
                UUID key = UUID.randomUUID();
                jdbc.update("""
                        INSERT INTO idempotency_keys (user_id, route, request_key, listing_id, request_hash,
                          status, claim_token, lease_until)
                        VALUES (?, 'POST /api/v1/listings/{id}/publish', ?, ?, ?, ?, ?, clock_timestamp() + (? * interval '1 second'))
                        """, owner, key, UUID.fromString(id), "0".repeat(64), state, Ids.newId(), seconds);
                mvc.perform(patch("/api/v1/listings/" + id).with(jwt().jwt(token -> token.subject(owner.toString())))
                                .contentType(MediaType.APPLICATION_JSON).content("{\"expectedContentVersion\":1,\"title\":\"Blocked\"}"))
                        .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("REQUEST_IN_PROGRESS"));
                mvc.perform(delete("/api/v1/listings/" + id).param("expectedContentVersion", "1")
                                .with(jwt().jwt(token -> token.subject(owner.toString()))))
                        .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("REQUEST_IN_PROGRESS"));
                jdbc.update("DELETE FROM idempotency_keys WHERE request_key=?", key);
            }
        }
    }

    @Test
    void currentStateProtectsReservationAndSoldButAllowsOfflineEditAndSoldArchive() throws Exception {
        UUID owner = Ids.newId();
        String id = create(owner, "Desk", 100, "Carlton").path("id").asText();
        for (String state : List.of("AVAILABLE", "RESERVED", "SOLD")) {
            project(id, state);
            String code = switch (state) {
                case "AVAILABLE" -> "STATE_CONFLICT";
                case "RESERVED" -> "LISTING_LOCKED";
                default -> "LISTING_SOLD";
            };
            mvc.perform(patch("/api/v1/listings/" + id).with(jwt().jwt(token -> token.subject(owner.toString())))
                            .contentType(MediaType.APPLICATION_JSON).content("{\"expectedContentVersion\":1,\"title\":\"Blocked\"}"))
                    .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value(code));
            if (!state.equals("SOLD")) {
                mvc.perform(delete("/api/v1/listings/" + id).param("expectedContentVersion", "1")
                                .with(jwt().jwt(token -> token.subject(owner.toString()))))
                        .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value(code));
            }
        }
        project(id, "OFFLINE");
        mvc.perform(patch("/api/v1/listings/" + id).with(jwt().jwt(token -> token.subject(owner.toString())))
                        .contentType(MediaType.APPLICATION_JSON).content("{\"expectedContentVersion\":1,\"title\":\"Allowed\"}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.tradabilityVersion").value(1));
        project(id, "SOLD");
        mvc.perform(delete("/api/v1/listings/" + id).param("expectedContentVersion", "2")
                        .with(jwt().jwt(token -> token.subject(owner.toString())))).andExpect(status().isNoContent());
        assertThat(jdbc.queryForObject("SELECT status FROM listings WHERE id=?", String.class, UUID.fromString(id))).isEqualTo("SOLD");
        mvc.perform(get("/api/v1/listings/" + id)).andExpect(status().isNotFound());
    }

    @Test
    void concurrentCreateHasOneListingAndConcurrentPatchHasOneWinner() throws Exception {
        UUID owner = Ids.newId(), key = UUID.randomUUID();
        String body = payload("Race", 100, "Carlton");
        var barrier = new CyclicBarrier(2);
        try (var executor = Executors.newFixedThreadPool(2)) {
            var calls = new ArrayList<Future<Integer>>();
            for (int i = 0; i < 2; i++) calls.add(executor.submit(() -> {
                barrier.await();
                return mvc.perform(post("/api/v1/listings").with(jwt().jwt(token -> token.subject(owner.toString())))
                                .header("Idempotency-Key", key).contentType(MediaType.APPLICATION_JSON).content(body))
                        .andReturn().getResponse().getStatus();
            }));
            var statuses = List.of(calls.get(0).get(), calls.get(1).get());
            assertThat(statuses).contains(201).allMatch(status -> status == 201 || status == 409);
        }
        UUID id = jdbc.queryForObject("SELECT id FROM listings WHERE seller_id=?", UUID.class, owner);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM listings WHERE seller_id=?", Integer.class, owner)).isEqualTo(1);
        var patchBarrier = new CyclicBarrier(2);
        try (var executor = Executors.newFixedThreadPool(2)) {
            var calls = new ArrayList<Future<Integer>>();
            for (int i = 0; i < 2; i++) calls.add(executor.submit(() -> {
                patchBarrier.await();
                return mvc.perform(patch("/api/v1/listings/" + id).with(jwt().jwt(token -> token.subject(owner.toString())))
                                .contentType(MediaType.APPLICATION_JSON).content("{\"expectedContentVersion\":1,\"title\":\"Winner\"}"))
                        .andReturn().getResponse().getStatus();
            }));
            assertThat(List.of(calls.get(0).get(), calls.get(1).get())).containsExactlyInAnyOrder(200, 409);
        }
        assertThat(jdbc.queryForObject("SELECT content_version FROM listings WHERE id=?", Long.class, id)).isEqualTo(2);
    }

    String payload(String title, long cents, String suburb) throws Exception {
        return json.writeValueAsString(Map.of("title", title, "description", "Used desk", "category", "furniture",
                "condition", "GOOD", "priceCents", cents, "imageRefs", List.of("demo/desk.jpg"), "suburb", suburb));
    }
}
