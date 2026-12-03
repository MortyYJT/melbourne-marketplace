package com.melbournemarketplace.search;

import static org.assertj.core.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import co.elastic.clients.elasticsearch._types.ElasticsearchException;

import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.testcontainers.elasticsearch.ElasticsearchContainer;
import org.testcontainers.junit.jupiter.*;

import java.time.Instant;
import java.util.*;

@SpringBootTest
@AutoConfigureMockMvc
@Testcontainers
class SearchTests {
    @Container
    static final ElasticsearchContainer ES =
            new ElasticsearchContainer("docker.elastic.co/elasticsearch/elasticsearch:8.17.4")
                    .withEnv("xpack.security.enabled", "false")
                    .withEnv("ES_JAVA_OPTS", "-Xms512m -Xmx512m")
                    .withCreateContainerCmdModifier(
                            cmd -> cmd.getHostConfig().withMemory(1280L * 1024 * 1024));

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry r) {
        r.add("marketplace.search.es-uri", ES::getHttpHostAddress);
    }

    @Autowired SearchIndex indexer;
    @Autowired ElasticsearchClient es;
    @Autowired ElasticsearchSearch search;
    @Autowired CursorCodec cursors;
    @Autowired MockMvc mvc;
    @Autowired org.elasticsearch.client.RestClient rest;
    @Autowired com.fasterxml.jackson.databind.ObjectMapper json;
    String index;

    @BeforeEach
    void create() throws Exception {
        index = indexer.create(UUID.randomUUID().toString());
        indexer.activate(index);
    }

    @AfterEach
    void delete() throws Exception {
        indexer.admin().delete(d -> d.index(index));
    }

    Snapshot snapshot(
            int id, long version, String suburb, String status, boolean visible, boolean deleted) {
        return new Snapshot(
                String.format("01950000-0000-7000-8000-%012d", id),
                "01950000-0000-7000-8000-000000000999",
                "Running chairs",
                "Tables for the garden",
                "furniture",
                "GOOD",
                status,
                suburb,
                1000L * id,
                version,
                1,
                1,
                Instant.parse("2026-12-01T00:00:00Z"),
                Instant.parse("2026-12-01T00:00:00Z"),
                visible,
                deleted,
                List.of("demo/chair.jpg"),
                null);
    }

    void write(Snapshot d) throws Exception {
        indexer.write(index, d);
    }

    void refresh() throws Exception {
        indexer.admin().refresh(r -> r.index(index));
    }

    SearchQuery query(
            String q,
            String category,
            Long min,
            Long max,
            String condition,
            String status,
            String origin,
            Double radius,
            SearchQuery.Sort sort,
            Integer size,
            String cursor) {
        return new SearchQuery(
                q,
                category,
                min,
                max,
                condition == null ? null : SearchQuery.Condition.valueOf(condition),
                status == null ? null : SearchQuery.Status.valueOf(status),
                origin,
                radius,
                sort,
                size,
                cursor);
    }

    @Test
    void strictMappingEnglishAnalyzerAndExternalVersion() throws Exception {
        var tokens =
                indexer.admin()
                        .analyze(
                                a ->
                                        a.index(index)
                                                .analyzer("english")
                                                .text("The running chairs and tables"));
        assertThat(tokens.tokens().stream().map(t -> t.token()).toList())
                .containsExactly("run", "chair", "tabl");
        write(snapshot(1, 2, "Carlton", "AVAILABLE", true, false));
        assertThatThrownBy(() -> write(snapshot(1, 1, "Carlton", "AVAILABLE", true, false)))
                .isInstanceOf(org.elasticsearch.client.ResponseException.class)
                .hasMessageContaining("version_conflict_engine_exception");
        assertThatThrownBy(
                        () ->
                                es.index(
                                        i ->
                                                i.index(index)
                                                        .id("bad")
                                                        .document(
                                                                co.elastic.clients.json.JsonData
                                                                        .fromJson(
                                                                                "{\"address\":\"not"
                                                                                    + " allowed\"}"))))
                .isInstanceOf(ElasticsearchException.class)
                .hasMessageContaining("strict_dynamic_mapping_exception");
        assertThatThrownBy(
                        () ->
                                es.index(
                                        i ->
                                                i.index(index)
                                                        .id("fractional")
                                                        .document(
                                                                co.elastic.clients.json.JsonData
                                                                        .fromJson(
                                                                                "{\"priceCents\":1.25}"))))
                .isInstanceOf(ElasticsearchException.class)
                .hasMessageContaining("document_parsing_exception");
        assertThat(
                        indexer.admin()
                                .getMapping(m -> m.index(index))
                                .get(index)
                                .mappings()
                                .dynamic()
                                .jsonValue())
                .isEqualTo("strict");
    }

    @Test
    void textFiltersVisibilityAndGeo() throws Exception {
        write(snapshot(1, 1, "Carlton", "AVAILABLE", true, false));
        write(snapshot(2, 1, "Richmond", "RESERVED", true, false));
        write(snapshot(3, 1, "Unknown", "AVAILABLE", true, false));
        write(snapshot(4, 1, "Carlton", "OFFLINE", false, false));
        write(snapshot(5, 1, "Carlton", "SOLD", true, true));
        refresh();
        var all =
                search.search(
                        query("chair", null, null, null, null, null, null, null, null, 20, null));
        assertThat(all.items()).hasSize(3);
        assertThat(
                        search.search(
                                        query(
                                                "chairs garden",
                                                null,
                                                null,
                                                null,
                                                null,
                                                null,
                                                null,
                                                null,
                                                null,
                                                20,
                                                null))
                                .items())
                .hasSize(3);
        assertThat(
                        search.search(
                                        query(
                                                "tables",
                                                "furniture",
                                                1000L,
                                                1500L,
                                                "GOOD",
                                                "AVAILABLE",
                                                null,
                                                null,
                                                null,
                                                20,
                                                null))
                                .items())
                .hasSize(1);
        assertThat(
                        search.search(
                                        query(
                                                null, "books", null, null, null, null, null, null,
                                                null, 20, null))
                                .items())
                .isEmpty();
        assertThat(
                        search.search(
                                        query(
                                                null, null, null, null, "NEW", null, null, null,
                                                null, 20, null))
                                .items())
                .isEmpty();
        assertThat(
                        search.search(
                                        query(
                                                null,
                                                null,
                                                null,
                                                null,
                                                null,
                                                "RESERVED",
                                                null,
                                                null,
                                                null,
                                                20,
                                                null))
                                .items())
                .hasSize(1);
        var geo =
                search.search(
                        query(
                                null,
                                null,
                                null,
                                null,
                                null,
                                null,
                                "Carlton",
                                1.0,
                                SearchQuery.Sort.DISTANCE,
                                20,
                                null));
        assertThat(geo.items()).hasSize(1);
        assertThat(geo.items().getFirst().suburb()).isEqualTo("Carlton");
    }

    @Test
    void httpPageExposesOnlyPublicFieldsAndDerivedCentroidDistance() throws Exception {
        write(snapshot(1, 1, "Carlton", "AVAILABLE", true, false));
        refresh();
        mvc.perform(
                        get("/api/v1/search/listings")
                                .param("q", "chairs")
                                .param("originSuburb", "Carlton")
                                .param("radiusKm", "1")
                                .header("X-Correlation-Id", "search-http-42"))
                .andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(header().string("X-Correlation-Id", "search-http-42"))
                .andExpect(jsonPath("$.items[0].distanceKm").value(0.0))
                .andExpect(jsonPath("$.items[0].location").doesNotExist())
                .andExpect(jsonPath("$.items[0].readVersion").doesNotExist());
    }

    Snapshot paginationSnapshot(int id, long version, boolean visible) {
        String[] suburbs = {
            "Carlton",
            "Carlton",
            "Fitzroy",
            "Melbourne",
            "Southbank",
            "Richmond",
            "Brunswick",
            "Carlton"
        };
        var base =
                snapshot(
                        id,
                        version,
                        suburbs[id - 1],
                        visible ? "AVAILABLE" : "OFFLINE",
                        visible,
                        !visible);
        var created = base.createdAt().minusSeconds(id == 2 ? 1 : id);
        return new Snapshot(
                base.id(),
                base.sellerId(),
                "chair ".repeat(id <= 2 ? 8 : 9 - id).trim(),
                "Garden tables",
                base.category(),
                base.condition(),
                base.status(),
                base.suburb(),
                base.priceCents(),
                version,
                1,
                1,
                created,
                created,
                visible,
                !visible,
                base.imageRefs(),
                null);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.EnumSource(SearchQuery.Sort.class)
    void pitPagesStayStableAcrossRefreshesWithIdTieBreaker(SearchQuery.Sort sort) throws Exception {
        String origin = sort == SearchQuery.Sort.DISTANCE ? "Carlton" : null;
        for (int i = 1; i <= 7; i++) write(paginationSnapshot(i, 1, true));
        refresh();
        var first =
                search.search(
                        query("chairs", null, null, null, null, null, origin, null, sort, 2, null));
        write(paginationSnapshot(8, 1, true));
        write(paginationSnapshot(3, 2, false));
        refresh();
        List<String> ids = new ArrayList<>();
        first.items().forEach(d -> ids.add(d.id()));
        String cursor = first.nextCursor();
        while (cursor != null) {
            var page =
                    search.search(
                            query(
                                    "chairs", null, null, null, null, null, origin, null, sort, 2,
                                    cursor));
            page.items().forEach(d -> ids.add(d.id()));
            cursor = page.nextCursor();
        }
        assertThat(ids)
                .containsExactly(
                        java.util.stream.IntStream.rangeClosed(1, 7)
                                .mapToObj(
                                        i ->
                                                snapshot(i, 1, "Carlton", "AVAILABLE", true, false)
                                                        .id())
                                .toArray(String[]::new));
        assertThat(
                        search.search(
                                        query(
                                                "chairs", null, null, null, null, null, origin,
                                                null, sort, 20, null))
                                .items())
                .hasSize(7);
    }

    @Test
    void cursorIsBoundToQuerySizeAndAbsoluteExpiry() throws Exception {
        write(snapshot(1, 1, "Carlton", "AVAILABLE", true, false));
        write(snapshot(2, 1, "Carlton", "AVAILABLE", true, false));
        refresh();
        var firstQuery = query("chairs", null, null, null, null, null, null, null, null, 1, null);
        var page = search.search(firstQuery);
        assertThat(page.cursorExpiresAt()).isBeforeOrEqualTo(Instant.now().plusSeconds(60));
        assertThatThrownBy(
                        () ->
                                search.search(
                                        query(
                                                "tables",
                                                null,
                                                null,
                                                null,
                                                null,
                                                null,
                                                null,
                                                null,
                                                null,
                                                1,
                                                page.nextCursor())))
                .isInstanceOf(com.melbournemarketplace.common.BusinessException.class);
        assertThatThrownBy(
                        () ->
                                search.search(
                                        query(
                                                "chairs",
                                                null,
                                                null,
                                                null,
                                                null,
                                                null,
                                                null,
                                                null,
                                                null,
                                                2,
                                                page.nextCursor())))
                .isInstanceOf(com.melbournemarketplace.common.BusinessException.class);
        String[] parts = page.nextCursor().split("\\.");
        byte[] signature = Base64.getUrlDecoder().decode(parts[1]);
        signature[0] ^= 1;
        String tampered =
                parts[0] + "." + Base64.getUrlEncoder().withoutPadding().encodeToString(signature);
        assertThatThrownBy(
                        () ->
                                search.search(
                                        query(
                                                "chairs", null, null, null, null, null, null, null,
                                                null, 1, tampered)))
                .isInstanceOf(com.melbournemarketplace.common.BusinessException.class);
        String expired =
                cursors.encode(
                        new CursorCodec.Cursor(
                                "es", "unused", 0, cursors.hash(firstQuery), List.of()));
        assertThatThrownBy(
                        () ->
                                search.search(
                                        query(
                                                "chairs", null, null, null, null, null, null, null,
                                                null, 1, expired)))
                .isInstanceOf(com.melbournemarketplace.common.BusinessException.class);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
    void firstPageFailureClosesItsNewPit(boolean parseFailure) throws Exception {
        if (parseFailure) {
            var doc =
                    (com.fasterxml.jackson.databind.node.ObjectNode)
                            json.valueToTree(snapshot(1, 1, "Carlton", "AVAILABLE", true, false));
            doc.put("createdAt", "2026-12-01");
            es.index(
                    i ->
                            i.index(index)
                                    .id("bad-source")
                                    .document(
                                            co.elastic.clients.json.JsonData.fromJson(
                                                    doc.toString())));
            refresh();
        } else {
            indexer.admin()
                    .putSettings(
                            s ->
                                    s.index(index)
                                            .withJson(
                                                    new java.io.StringReader(
                                                            "{\"index.max_result_window\":1}")));
        }
        assertThat(openContexts()).isZero();
        assertThatThrownBy(
                        () ->
                                search.search(
                                        query(
                                                null, null, null, null, null, null, null, null,
                                                null, 20, null)))
                .isInstanceOfAny(java.io.IOException.class, RuntimeException.class);
        assertThat(openContexts()).isZero();
    }

    long openContexts() throws Exception {
        var response =
                rest.performRequest(
                        new org.elasticsearch.client.Request(
                                "GET", "/" + index + "/_stats/search"));
        try (var input = response.getEntity().getContent()) {
            return json.readTree(input).at("/_all/total/search/open_contexts").longValue();
        }
    }
}
