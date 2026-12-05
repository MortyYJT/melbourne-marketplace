package com.melbournemarketplace.listing;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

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

/** A few accounts must not be able to fill the global cap: each seller also has a byte cap. */
@SpringBootTest
@AutoConfigureMockMvc
class PhotoSellerBytesTests extends ListingInfrastructureTest {
    static final long SELLER_BYTES = 4_000;
    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate jdbc;

    @DynamicPropertySource
    static void photos(DynamicPropertyRegistry properties) {
        properties.add("marketplace.photos.dir", () -> PhotoTestSupport.DIR.toString());
        properties.add("marketplace.photos.max-bytes-per-seller", () -> SELLER_BYTES);
    }

    @BeforeEach
    void emptyRegistry() { jdbc.update("DELETE FROM listing_photos"); }

    @Test
    void perSellerByteCapStopsOneAccountWhileOthersStillUpload() throws Exception {
        UUID seller = Ids.newId();
        int stored = 0;
        while (true) {
            var response = mvc.perform(PhotoTestSupport.upload(seller, UUID.randomUUID(), JpegFixtures.jpeg(64, 48), JpegFixtures.jpeg(16, 12)))
                    .andReturn().getResponse();
            if (response.getStatus() == 409) {
                assertThat(response.getContentAsString()).contains("PHOTO_QUOTA_EXCEEDED");
                break;
            }
            assertThat(response.getStatus()).isEqualTo(201);
            assertThat(++stored).isLessThan(100);   // the count cap (100) is not what stopped it
        }
        assertThat(jdbc.queryForObject("SELECT COALESCE(sum(bytes), 0) FROM listing_photos WHERE seller_id=?", Long.class, seller))
                .isLessThanOrEqualTo(SELLER_BYTES);
        // The cap is per seller: another account is unaffected by the first one's usage.
        mvc.perform(PhotoTestSupport.upload(Ids.newId(), UUID.randomUUID(), JpegFixtures.jpeg(16, 12), JpegFixtures.jpeg(16, 12)))
                .andExpect(status().isCreated());
    }
}
