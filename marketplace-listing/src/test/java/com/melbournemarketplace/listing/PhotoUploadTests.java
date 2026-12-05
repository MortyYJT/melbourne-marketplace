package com.melbournemarketplace.listing;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.reset;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.melbournemarketplace.common.Ids;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

@SpringBootTest
@AutoConfigureMockMvc
class PhotoUploadTests extends ListingInfrastructureTest {
    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @Autowired JdbcTemplate jdbc;
    @MockitoSpyBean PhotoStore store;

    @DynamicPropertySource
    static void photos(DynamicPropertyRegistry properties) {
        properties.add("marketplace.photos.dir", () -> PhotoTestSupport.DIR.toString());
    }

    long tmpFiles() throws Exception { return PhotoTestSupport.fileCount(PhotoTestSupport.DIR.resolve("tmp")); }

    byte[] image() throws Exception { return JpegFixtures.jpeg(320, 240); }

    byte[] thumb() throws Exception { return JpegFixtures.jpeg(80, 60); }

    JsonNode stored(MvcResult result) throws Exception { return json.readTree(result.getResponse().getContentAsString()); }

    @Test
    void validUploadWritesSanitisedFilesAndARegistryRow() throws Exception {
        long tmpBefore = tmpFiles();
        UUID seller = Ids.newId();
        var body = stored(mvc.perform(PhotoTestSupport.upload(seller, UUID.randomUUID(), image(), thumb()))
                .andExpect(status().isCreated()).andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.width").value(320)).andExpect(jsonPath("$.height").value(240)).andReturn());
        String ref = body.path("ref").asText();
        assertThat(ref).matches("p/[0-9a-f]{8}-[0-9a-f]{4}-7[0-9a-f]{3}-[0-9a-f]{4}-[0-9a-f]{12}\\.jpg");
        Path file = PhotoTestSupport.DIR.resolve(ref);
        Path thumbFile = PhotoTestSupport.DIR.resolve(ref.replace(".jpg", "-t.jpg"));
        assertThat(body.path("bytes").asLong()).isEqualTo(Files.size(file) + Files.size(thumbFile));
        var row = jdbc.queryForMap("SELECT seller_id, bytes, width, height FROM listing_photos WHERE id=?",
                UUID.fromString(ref.substring(2, 38)));
        assertThat(row.get("seller_id")).isEqualTo(seller);
        assertThat(((Number) row.get("bytes")).longValue()).isEqualTo(body.path("bytes").asLong());
        assertThat(tmpFiles()).isEqualTo(tmpBefore);
        // Permissions are set by the service, not the umask: nginx reads, nobody else writes.
        assertThat(java.nio.file.attribute.PosixFilePermissions.toString(Files.getPosixFilePermissions(file))).isEqualTo("rw-r--r--");
        assertThat(java.nio.file.attribute.PosixFilePermissions.toString(Files.getPosixFilePermissions(file.getParent()))).isEqualTo("rwxr-xr-x");
    }

    @Test
    void exifGpsAndTrailingBytesNeverReachTheDisk() throws Exception {
        byte[] dirty = JpegFixtures.append(JpegFixtures.withSegmentsAfterSoi(image(), JpegFixtures.exifWithGps()),
                "<script>x</script>".getBytes());
        var ref = stored(mvc.perform(PhotoTestSupport.upload(Ids.newId(), UUID.randomUUID(), dirty, thumb()))
                .andExpect(status().isCreated()).andReturn()).path("ref").asText();
        byte[] onDisk = Files.readAllBytes(PhotoTestSupport.DIR.resolve(ref));
        assertThat(JpegFixtures.indexOf(onDisk, "GPSLatitude".getBytes())).isEqualTo(-1);
        assertThat(JpegFixtures.indexOf(onDisk, "<script>".getBytes())).isEqualTo(-1);
    }

    @Test
    void sameKeyReplaysTheStoredResponseWithoutStoringAgain() throws Exception {
        UUID seller = Ids.newId(), key = UUID.randomUUID();
        long before = PhotoTestSupport.fileCount(PhotoTestSupport.DIR.resolve("p"));
        var first = mvc.perform(PhotoTestSupport.upload(seller, key, image(), thumb())).andExpect(status().isCreated()).andReturn();
        mvc.perform(PhotoTestSupport.upload(seller, key, image(), thumb())).andExpect(status().isCreated())
                .andExpect(content().json(first.getResponse().getContentAsString(), true));
        assertThat(PhotoTestSupport.fileCount(PhotoTestSupport.DIR.resolve("p"))).isEqualTo(before + 2);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM listing_photos WHERE seller_id=?", Integer.class, seller)).isEqualTo(1);
        // Same key with different bytes is a client bug, not a retry.
        mvc.perform(PhotoTestSupport.upload(seller, key, JpegFixtures.jpeg(100, 100), thumb()))
                .andExpect(status().isUnprocessableEntity()).andExpect(jsonPath("$.code").value("IDEMPOTENCY_KEY_REUSED"));
        // The key is scoped to the user.
        UUID other = Ids.newId();
        var second = stored(mvc.perform(PhotoTestSupport.upload(other, key, image(), thumb())).andExpect(status().isCreated()).andReturn());
        assertThat(second.path("ref").asText()).isNotEqualTo(stored(first).path("ref").asText());
    }

    @Test
    void concurrentRetriesWithOneKeyStoreOnePhoto() throws Exception {
        UUID seller = Ids.newId(), key = UUID.randomUUID();
        byte[] image = image(), thumb = thumb();
        var barrier = new CyclicBarrier(4);
        var pool = Executors.newFixedThreadPool(4);
        try {
            var futures = java.util.stream.IntStream.range(0, 4).mapToObj(i -> pool.submit(() -> {
                barrier.await();
                return mvc.perform(PhotoTestSupport.upload(seller, key, image, thumb)).andReturn().getResponse();
            })).toList();
            var refs = new java.util.HashSet<String>();
            for (var future : futures) {
                var response = future.get();
                assertThat(response.getStatus()).isEqualTo(201);
                refs.add(json.readTree(response.getContentAsString()).path("ref").asText());
            }
            assertThat(refs).hasSize(1);
        } finally {
            pool.shutdownNow();
        }
        assertThat(jdbc.queryForObject("SELECT count(*) FROM listing_photos WHERE seller_id=?", Integer.class, seller)).isEqualTo(1);
    }

    @Test
    void rejectedUploadsLeaveNothingBehind() throws Exception {
        long tmpBefore = tmpFiles();
        long rows = jdbc.queryForObject("SELECT count(*) FROM listing_photos", Long.class);
        long files = PhotoTestSupport.fileCount(PhotoTestSupport.DIR.resolve("p"));
        UUID seller = Ids.newId();
        mvc.perform(PhotoTestSupport.upload(seller, UUID.randomUUID(), "not a jpeg".getBytes(), thumb()))
                .andExpect(status().isUnprocessableEntity()).andExpect(jsonPath("$.code").value("UNPROCESSABLE_CONTENT"));
        mvc.perform(PhotoTestSupport.upload(seller, UUID.randomUUID(), image(), "not a jpeg".getBytes()))
                .andExpect(status().isUnprocessableEntity());
        mvc.perform(PhotoTestSupport.upload(seller, UUID.randomUUID(), image(), JpegFixtures.jpeg(513, 20)))
                .andExpect(status().isUnprocessableEntity());
        mvc.perform(PhotoTestSupport.upload(seller, UUID.randomUUID(), JpegFixtures.jpeg(2049, 10), thumb()))
                .andExpect(status().isUnprocessableEntity());
        assertThat(jdbc.queryForObject("SELECT count(*) FROM listing_photos", Long.class)).isEqualTo(rows);
        assertThat(PhotoTestSupport.fileCount(PhotoTestSupport.DIR.resolve("p"))).isEqualTo(files);
        assertThat(tmpFiles()).isEqualTo(tmpBefore);
    }

    @Test
    void partSizeLimitsAndDeclaredTypeAreEnforced() throws Exception {
        UUID seller = Ids.newId();
        byte[] bigImage = new byte[512 * 1024 + 1], bigThumb = new byte[64 * 1024 + 1];
        mvc.perform(PhotoTestSupport.upload(seller, UUID.randomUUID(), bigImage, thumb()))
                .andExpect(status().isPayloadTooLarge()).andExpect(jsonPath("$.code").value("PAYLOAD_TOO_LARGE"));
        mvc.perform(PhotoTestSupport.upload(seller, UUID.randomUUID(), image(), bigThumb)).andExpect(status().isPayloadTooLarge());
        mvc.perform(multipart("/api/v1/photos")
                        .file(new MockMultipartFile("image", "a.png", "image/png", image()))
                        .file(new MockMultipartFile("thumb", "t.jpg", "image/jpeg", thumb()))
                        .with(jwt().jwt(token -> token.subject(seller.toString())))
                        .header("Idempotency-Key", UUID.randomUUID()))
                .andExpect(status().isUnsupportedMediaType()).andExpect(jsonPath("$.code").value("UNSUPPORTED_MEDIA_TYPE"));
    }

    @Test
    void missingPartsKeyOrTokenAreClientErrors() throws Exception {
        UUID seller = Ids.newId();
        var jwt = jwt().jwt(token -> token.subject(seller.toString()));
        mvc.perform(multipart("/api/v1/photos").file(new MockMultipartFile("image", "a.jpg", "image/jpeg", image()))
                        .with(jwt).header("Idempotency-Key", UUID.randomUUID()))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("VALIDATION_FAILED"));
        mvc.perform(multipart("/api/v1/photos").file(new MockMultipartFile("image", "a.jpg", "image/jpeg", image()))
                        .file(new MockMultipartFile("thumb", "t.jpg", "image/jpeg", thumb())).with(jwt))
                .andExpect(status().isBadRequest());
        mvc.perform(multipart("/api/v1/photos").file(new MockMultipartFile("image", "a.jpg", "image/jpeg", image()))
                        .file(new MockMultipartFile("thumb", "t.jpg", "image/jpeg", thumb()))
                        .header("Idempotency-Key", UUID.randomUUID()))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void freeSpaceFloorRefusesNewUploadsButStillReplays() throws Exception {
        long tmpBefore = tmpFiles();
        UUID seller = Ids.newId(), key = UUID.randomUUID();
        var first = mvc.perform(PhotoTestSupport.upload(seller, key, image(), thumb())).andExpect(status().isCreated()).andReturn();
        doReturn(0L).when(store).usableSpace();
        try {
            mvc.perform(PhotoTestSupport.upload(seller, UUID.randomUUID(), image(), thumb()))
                    .andExpect(status().is(507)).andExpect(jsonPath("$.code").value("PHOTO_STORAGE_FULL"));
            mvc.perform(PhotoTestSupport.upload(seller, key, image(), thumb())).andExpect(status().isCreated())
                    .andExpect(content().json(first.getResponse().getContentAsString(), true));
        } finally {
            reset(store);
        }
        assertThat(tmpFiles()).isEqualTo(tmpBefore);
    }

    @Test
    void aFailureCreatingTheSecondTempFileDoesNotLeakTheFirst() throws Exception {
        long tmpBefore = tmpFiles();
        doThrow(new java.io.IOException("no space")).when(store).tempFile(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.eq(true));
        try {
            mvc.perform(PhotoTestSupport.upload(Ids.newId(), UUID.randomUUID(), image(), thumb())).andExpect(status().is5xxServerError());
        } finally {
            reset(store);
        }
        assertThat(tmpFiles()).isEqualTo(tmpBefore);
    }
}
