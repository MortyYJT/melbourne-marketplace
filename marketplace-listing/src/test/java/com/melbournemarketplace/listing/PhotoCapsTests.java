package com.melbournemarketplace.listing;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import com.melbournemarketplace.common.Ids;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;

@SpringBootTest
@AutoConfigureMockMvc
class PhotoCapsTests extends ListingInfrastructureTest {
    static final long MAX_BYTES = 12_000;
    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate jdbc;

    @DynamicPropertySource
    static void photos(DynamicPropertyRegistry properties) {
        properties.add("marketplace.photos.dir", () -> PhotoTestSupport.DIR.toString());
        properties.add("marketplace.photos.max-per-seller", () -> 3);
        properties.add("marketplace.photos.max-bytes", () -> MAX_BYTES);
    }

    @BeforeEach
    void emptyRegistry() { jdbc.update("DELETE FROM listing_photos"); }

    @Test
    void perSellerCapStopsOneAccountOnly() throws Exception {
        UUID seller = Ids.newId();
        for (int i = 0; i < 3; i++) {
            mvc.perform(PhotoTestSupport.upload(seller, UUID.randomUUID(), JpegFixtures.jpeg(64, 48), JpegFixtures.jpeg(16, 12)))
                    .andExpect(status().isCreated());
        }
        mvc.perform(PhotoTestSupport.upload(seller, UUID.randomUUID(), JpegFixtures.jpeg(64, 48), JpegFixtures.jpeg(16, 12)))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("PHOTO_QUOTA_EXCEEDED"));
        mvc.perform(PhotoTestSupport.upload(Ids.newId(), UUID.randomUUID(), JpegFixtures.jpeg(64, 48), JpegFixtures.jpeg(16, 12)))
                .andExpect(status().isCreated());
    }

    @Test
    void globalByteCapIsExactAndEvictsNothing() throws Exception {
        UUID firstSeller = Ids.newId(), firstKey = UUID.randomUUID();
        var first = mvc.perform(PhotoTestSupport.upload(firstSeller, firstKey, JpegFixtures.jpeg(64, 48), JpegFixtures.jpeg(16, 12)))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString();
        int stored = 1;
        while (true) {
            var response = mvc.perform(PhotoTestSupport.upload(Ids.newId(), UUID.randomUUID(), JpegFixtures.jpeg(64, 48), JpegFixtures.jpeg(16, 12)))
                    .andReturn().getResponse();
            if (response.getStatus() == 507) {
                assertThat(response.getContentAsString()).contains("PHOTO_STORAGE_FULL");
                break;
            }
            assertThat(response.getStatus()).isEqualTo(201);
            assertThat(++stored).isLessThan(30);
        }
        assertThat(jdbc.queryForObject("SELECT sum(bytes) FROM listing_photos", Long.class)).isLessThanOrEqualTo(MAX_BYTES);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM listing_photos", Integer.class)).isEqualTo(stored);
        // A retry of an already stored upload still succeeds while the store is full.
        mvc.perform(PhotoTestSupport.upload(firstSeller, firstKey, JpegFixtures.jpeg(64, 48), JpegFixtures.jpeg(16, 12)))
                .andExpect(status().isCreated()).andExpect(content().json(first, true));
    }
}
