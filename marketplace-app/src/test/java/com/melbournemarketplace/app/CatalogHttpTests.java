package com.melbournemarketplace.app;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.HashSet;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class CatalogHttpTests extends DraftHttpSupport {
    private static final String VERSION = "abs-2021-2gmel-v1";
    private static final String CBD = "cb5eea5c-6b40-557e-a419-af0912b4e9f9";

    private HttpRequest.Builder request(String path) {
        return HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/api/v1/" + path));
    }

    private JsonNode read(String path, String version) throws Exception {
        HttpResponse<String> response = api.send(request(path));
        var body = api.expect(response, 200);
        assertThat(response.headers().allValues("Set-Cookie")).isEmpty();
        assertThat(response.headers().allValues("X-Dictionary-Version")).containsExactly(version);
        assertThat(body.isArray()).isTrue();
        return body;
    }

    @Test
    void guestLookupUsesLiteralFragmentsAndOneIdentifierForBothMelbournePostcodes() throws Exception {
        var all = read("suburbs", VERSION);
        assertThat(all.size()).isEqualTo(572);
        assertThat(read("suburbs", VERSION)).isEqualTo(all);
        var ids = new HashSet<UUID>();
        String previous = "";
        for (var row : all) {
            assertThat(row.size()).isEqualTo(4);
            assertThat(ids.add(UUID.fromString(row.required("id").asText()))).isTrue();
            assertThat(row.required("datasetVersion").asText()).isEqualTo(VERSION);
            assertThat(row.required("postcode").asText()).matches("[0-9]{4}");
            String name = row.required("name").asText();
            assertThat(name).isNotBlank().isGreaterThanOrEqualTo(previous);
            previous = name;
        }
        var melbourne = read("suburbs?q=3000", VERSION);
        assertThat(melbourne).isEqualTo(json.readTree("""
                [{"id":"%s","name":"Melbourne","postcode":"3000","datasetVersion":"%s"}]
                """.formatted(CBD, VERSION)));
        assertThat(read("suburbs?q=3004", VERSION)).isEqualTo(melbourne);
        assertThat(read("suburbs?q=3977", VERSION).size()).isEqualTo(11);
        assertThat(read("suburbs?q=%C2%A0bOtSfOrD%20", VERSION).get(0).get("name").asText())
                .isEqualTo("Abbotsford (Vic.)");
        for (var q : List.of("%25", "_", "9999", "%27")) {
            assertThat(read("suburbs?q=" + q, VERSION).size()).isZero();
        }
        for (var q : List.of("", "%20", "%C2%A0%E2%80%AF", "%00", "3004&q=3977")) {
            error(api.send(request("suburbs?q=" + q)), 400, "BAD_REQUEST", false);
        }
    }

    @Test
    void enabledCategoriesHaveTwoLabelsAndDisabledParentsHideTheSubtree() throws Exception {
        var all = read("categories", "categories-v1");
        assertThat(read("categories", "categories-v1")).isEqualTo(all);
        var ids = new HashSet<UUID>();
        var roots = new HashSet<String>();
        for (var row : all) {
            assertThat(ids.add(UUID.fromString(row.required("id").asText()))).isTrue();
            assertThat(row.required("nameEn").asText()).isNotBlank();
            assertThat(row.required("nameZh").asText()).isNotBlank();
            if (row.has("parentId")) {
                assertThat(row.size()).isEqualTo(4);
                assertThat(roots).contains(row.get("parentId").asText());
            } else {
                assertThat(row.size()).isEqualTo(3);
                roots.add(row.get("id").asText());
            }
        }
        var parent = "1c0349ac-49a3-5991-8c3b-512c84bc9357";
        var leaf = "74fc7185-a730-5905-b515-b6073cf787e1";
        assertThat(roots).contains(parent);
        assertThat(ids).contains(UUID.fromString(leaf));
        try {
            jdbc.update("UPDATE categories SET enabled=false WHERE code='furniture.chairs'");
            var children = read("categories", "categories-v1");
            assertThat(children.size()).isEqualTo(all.size() - 1);
            assertThat(children.toString()).contains(parent).doesNotContain(leaf);
            jdbc.update("UPDATE categories SET enabled=false WHERE code='furniture'");
            var hidden = read("categories", "categories-v1");
            assertThat(hidden.toString()).doesNotContain(parent, leaf);
            assertThat(hidden.size()).isLessThan(children.size() - 1);
        } finally {
            jdbc.update("UPDATE categories SET enabled=true WHERE code IN ('furniture','furniture.chairs')");
        }
        assertThat(read("categories", "categories-v1")).isEqualTo(all);
    }

    @Test
    void dictionaryIdsCanBeUsedInAnAuthenticatedDraft() throws Exception {
        var categories = read("categories", "categories-v1");
        var leaf = categories.valueStream().filter(c -> c.has("parentId")).findFirst().orElseThrow();
        var suburb = read("suburbs?q=3004", VERSION).get(0);
        var body = json.createObjectNode().put("categoryId", leaf.get("id").asText())
                .put("suburbId", suburb.get("id").asText());
        var draft = created(body.toString(), key);
        assertThat(jdbc.queryForObject("""
                SELECT category_id::text=? AND suburb_id::text=? FROM listing_versions
                WHERE listing_id::text=? AND version_no=1
                """, Boolean.class, leaf.get("id").asText(), CBD, draft.get("listingId").asText())).isTrue();
        for (var path : List.of("categories", "suburbs")) {
            api.expect(api.send(request(path).POST(HttpRequest.BodyPublishers.noBody())), 401);
            api.expect(api.send(request(path).header("Authorization", "Bearer invalid")), 401);
        }
    }
}
