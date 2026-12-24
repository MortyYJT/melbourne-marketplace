package com.melbournemarketplace.search;

import static org.assertj.core.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

@SpringBootTest
class CdcSnapshotMapperTests {
    @Autowired ObjectMapper json;
    @Autowired org.springframework.context.ApplicationContext context;

    @Test
    void defaultProfileDoesNotCreateAnEngineOrConnection() {
        assertThat(context.getBeansOfType(CdcRuntime.class)).isEmpty();
        assertThat(context.getBeansOfType(CdcSettings.class)).isEmpty();
    }

    @Test
    void mapsCompleteAfterAndRejectsMissingToast() throws Exception {
        var mapper = new CdcSnapshotMapper(json, new Centroids());
        var after =
                json.readTree(
                        """
{"id":"01950000-0000-7000-8000-000000000001","seller_id":"01950000-0000-7000-8000-000000000002",
 "title":"Chair","description":"Complete text","category":"furniture","condition":"GOOD",
 "status":"AVAILABLE","suburb":"Carlton","price_cents":1234,"read_version":7,
 "content_version":2,"tradability_version":3,"created_at":"2026-12-01T00:00:00Z",
 "updated_at":"2026-12-02T00:00:00Z","archived":false,"image_refs":["demo/chair.jpg"]}
""");
        var doc = mapper.map(after);
        assertThat(doc.version()).isEqualTo(7);
        assertThat(doc.body().path("location").path("lat").asDouble()).isEqualTo(-37.800);
        assertThat(doc.body().path("visible").asBoolean()).isTrue();
        ((com.fasterxml.jackson.databind.node.ObjectNode) after)
                .put("description", "__debezium_unavailable_value");
        assertThatThrownBy(() -> mapper.map(after)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void archivedAfterBecomesSmallVersionedTombstone() throws Exception {
        var mapper = new CdcSnapshotMapper(json, new Centroids());
        var row = json.readTree("{\"id\":\"archived-id\",\"read_version\":9,\"archived\":true}");
        var doc = mapper.map(row);
        assertThat(doc.body().size()).isEqualTo(4);
        assertThat(doc.body().path("visible").asBoolean()).isFalse();
        assertThat(doc.body().path("deleted").asBoolean()).isTrue();
        assertThat(doc.version()).isEqualTo(9);
    }
}
