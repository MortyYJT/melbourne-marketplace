package com.melbournemarketplace.listing;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.melbournemarketplace.common.Ids;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.reset;
import org.springframework.test.web.servlet.MockMvc;

@SpringBootTest
@AutoConfigureMockMvc
class PhotoGcTests extends ListingInfrastructureTest {
    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @Autowired JdbcTemplate jdbc;
    @Autowired PhotoGc gc;
    @Autowired PhotoMapper photoMapper;
    @Autowired PhotoRegistry registry;
    @MockitoSpyBean PhotoStore store;

    @DynamicPropertySource
    static void photos(DynamicPropertyRegistry properties) {
        properties.add("marketplace.photos.dir", () -> PhotoTestSupport.DIR.toString());
    }

    @BeforeEach
    void emptyRegistry() { jdbc.update("DELETE FROM listing_photos"); }

    /** Uploads a photo and returns its id; {@code ageHours} backdates row and files. */
    UUID photo(UUID seller, long ageHours) throws Exception {
        var ref = json.readTree(mvc.perform(PhotoTestSupport.upload(seller, UUID.randomUUID(), JpegFixtures.jpeg(64, 48), JpegFixtures.jpeg(16, 12)))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString()).path("ref").asText();
        UUID id = UUID.fromString(ref.substring(2, 38));
        jdbc.update("UPDATE listing_photos SET created_at = clock_timestamp() - make_interval(hours => ?::int) WHERE id=?", ageHours, id);
        age(file(id), ageHours);
        age(thumb(id), ageHours);
        return id;
    }

    Path file(UUID id) { return PhotoTestSupport.DIR.resolve("p/" + id + ".jpg"); }

    Path thumb(UUID id) { return PhotoTestSupport.DIR.resolve("p/" + id + "-t.jpg"); }

    void age(Path path, long hours) throws Exception {
        Files.setLastModifiedTime(path, FileTime.from(Instant.now().minus(hours, ChronoUnit.HOURS)));
    }

    UUID listing(UUID seller, UUID... photos) throws Exception {
        var refs = java.util.Arrays.stream(photos).map(id -> "p/" + id + ".jpg").toList();
        var body = json.writeValueAsString(Map.of("title", "Desk", "description", "Used desk", "category", "furniture",
                "condition", "GOOD", "priceCents", 100, "imageRefs", refs, "suburb", "Carlton"));
        var created = json.readTree(mvc.perform(post("/api/v1/listings").with(jwt().jwt(token -> token.subject(seller.toString())))
                        .header("Idempotency-Key", UUID.randomUUID()).contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString());
        return UUID.fromString(created.path("id").asText());
    }

    boolean exists(UUID id) {
        return jdbc.queryForObject("SELECT count(*) FROM listing_photos WHERE id=?", Integer.class, id) == 1
                && Files.exists(file(id)) && Files.exists(thumb(id));
    }

    boolean gone(UUID id) {
        return jdbc.queryForObject("SELECT count(*) FROM listing_photos WHERE id=?", Integer.class, id) == 0
                && !Files.exists(file(id)) && !Files.exists(thumb(id));
    }

    @Test
    void unreferencedPhotosAreKeptForADayThenDeleted() throws Exception {
        UUID seller = Ids.newId();
        UUID fresh = photo(seller, 1), stale = photo(seller, 25);
        gc.collect();
        assertThat(exists(fresh)).isTrue();
        assertThat(gone(stale)).isTrue();
    }

    @Test
    void referencedPhotosSurviveEvenWhenOld() throws Exception {
        UUID seller = Ids.newId();
        UUID used = photo(seller, 100), unused = photo(seller, 100);
        listing(seller, used);
        gc.collect();
        assertThat(exists(used)).isTrue();
        assertThat(gone(unused)).isTrue();
    }

    @Test
    void archivedListingsKeepTheirPhotosForThirtyDays() throws Exception {
        UUID seller = Ids.newId();
        UUID recent = photo(seller, 100), old = photo(seller, 100);
        UUID recentListing = listing(seller, recent), oldListing = listing(seller, old);
        jdbc.update("UPDATE listings SET archived=true, updated_at=clock_timestamp() - interval '29 days' WHERE id=?", recentListing);
        jdbc.update("UPDATE listings SET archived=true, updated_at=clock_timestamp() - interval '31 days' WHERE id=?", oldListing);
        gc.collect();
        assertThat(exists(recent)).isTrue();
        assertThat(gone(old)).isTrue();
    }

    @Test
    void crashLeftoversWithoutARowAreSweptAfterADay() throws Exception {
        UUID orphanOld = Ids.newId(), orphanNew = Ids.newId();
        for (UUID id : List.of(orphanOld, orphanNew)) {
            Files.createDirectories(PhotoTestSupport.DIR.resolve("p"));
            Files.writeString(file(id), "x");
            Files.writeString(thumb(id), "x");
        }
        age(file(orphanOld), 30);
        age(thumb(orphanOld), 30);
        Path tmpOld = PhotoTestSupport.DIR.resolve("tmp/" + Ids.newId() + ".jpg"), tmpNew = PhotoTestSupport.DIR.resolve("tmp/" + Ids.newId() + ".jpg");
        Files.createDirectories(tmpOld.getParent());
        Files.writeString(tmpOld, "x");
        Files.writeString(tmpNew, "x");
        age(tmpOld, 30);
        gc.collect();
        assertThat(file(orphanOld)).doesNotExist();
        assertThat(thumb(orphanOld)).doesNotExist();
        assertThat(file(orphanNew)).exists();
        assertThat(tmpOld).doesNotExist();
        assertThat(tmpNew).exists();
        Files.delete(tmpNew); // the photos directory is shared with the other photo tests
        Files.delete(file(orphanNew));
        Files.delete(thumb(orphanNew));
    }

    @Test
    void rowsWhoseFilesAreMissingStayAndDoNotBreakTheRun() throws Exception {
        UUID seller = Ids.newId();
        UUID drifted = photo(seller, 1), other = photo(seller, 25);
        Files.delete(file(drifted));
        gc.collect();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM listing_photos WHERE id=?", Integer.class, drifted)).isEqualTo(1);
        assertThat(gone(other)).isTrue();
    }

    @Test
    void aListingAttachedAfterTheCandidatesWereChosenKeepsItsPhoto() throws Exception {
        UUID seller = Ids.newId();
        UUID photo = photo(seller, 100);
        assertThat(photoMapper.expiredUnreferenced()).contains(photo);       // the GC has picked it ...
        listing(seller, photo);                                              // ... then a seller attaches it
        assertThat(registry.deleteIfUnreferenced(photo)).isFalse();          // the delete re-checks and refuses
        assertThat(exists(photo)).isTrue();
        jdbc.update("UPDATE listings SET archived=true, updated_at=clock_timestamp() - interval '31 days' WHERE image_refs @> ARRAY[?::text]", "p/" + photo + ".jpg");
        assertThat(registry.deleteIfUnreferenced(photo)).isTrue();           // once it is really unreferenced it goes
    }

    @Test
    void onePhotoThatCannotBeRemovedDoesNotStopTheRun() throws Exception {
        UUID seller = Ids.newId();
        UUID stuck = photo(seller, 100), other = photo(seller, 100);
        doThrow(new java.io.IOException("disk says no")).when(store).delete(eq(stuck));
        try {
            gc.collect();
        } finally {
            reset(store);
        }
        assertThat(gone(other)).isTrue();                                    // the rest of the batch was handled
        // The stuck photo's row is gone (row first) and its files, now without a row, were swept in the same run.
        assertThat(jdbc.queryForObject("SELECT count(*) FROM listing_photos WHERE id=?", Integer.class, stuck)).isZero();
        assertThat(file(stuck)).doesNotExist();
    }

    @Test
    void aDirectoryWithAPhotoNameDoesNotBreakTheSweep() throws Exception {
        UUID name = Ids.newId();
        Files.createDirectories(file(name).resolve("inner"));                 // a non-empty directory called <uuid>.jpg
        Files.writeString(file(name).resolve("inner/keep.txt"), "x");
        age(file(name), 30);
        UUID seller = Ids.newId();
        UUID stale = photo(seller, 25);
        gc.collect();
        assertThat(file(name)).isDirectory();
        assertThat(gone(stale)).isTrue();                                    // later steps still ran
        Files.delete(file(name).resolve("inner/keep.txt"));
        Files.delete(file(name).resolve("inner"));
        Files.delete(file(name));
    }
}
