package com.melbournemarketplace.app;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class PhotoValidationTests extends PhotoHttpSupport {
    @Test
    void unconfiguredStorageRejectsUploadsButLeavesDraftsAvailable() throws Exception {
        var file = jpeg(10, 10);
        api.expect(upload(null, file, file, key), 401);
        error(upload(access, file, file, key), 503, "DEPENDENCY_UNAVAILABLE", true);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM photos WHERE owner_id=?", Integer.class, owner)).isZero();
        created("{}", key);
    }

    @Test
    void requiresOneKeyAndExactlyTheTwoDeclaredParts() throws Exception {
        var bytes = jpeg(4, 4);
        var image = new FilePart("image", bytes);
        var thumb = new FilePart("thumb", bytes);
        var extra = new FilePart("extra", bytes);
        for (var parts : List.of(List.of(image), List.of(thumb), List.of(image, image), List.of(thumb, thumb),
                List.of(thumb, extra), List.of(thumb, image, thumb), List.of(thumb, image, extra))) {
            error(multipart(access, parts, key), 400, "BAD_REQUEST", false);
        }
        for (String[] keys : List.of(new String[0], new String[]{" "}, new String[]{"a", "b"},
                new String[]{"k".repeat(129)})) {
            error(upload(access, bytes, bytes, keys), 400, "BAD_REQUEST", false);
        }
    }

    @Test
    void validatesBothFilesBeforeWritingAnything() throws Exception {
        var small = jpeg(32, 20);
        for (var bad : List.of(new byte[0], new byte[]{1, 2, 3}, Arrays.copyOf(small, small.length - 10),
                new byte[]{(byte) 255, (byte) 216, (byte) 255, (byte) 217})) {
            error(upload(access, bad, small, key), 422, "VALIDATION_FAILED", false);
            error(upload(access, small, bad, key), 422, "VALIDATION_FAILED", false);
        }
        for (var bad : List.of(jpeg(2049, 10), jpeg(10, 2049), jpeg(2001, 2000),
                padded(small, 512 * 1024 + 1, "x"), new byte[1100000])) {
            error(upload(access, bad, small, key), 422, "VALIDATION_FAILED", false);
        }
        for (var bad : List.of(jpeg(513, 5), jpeg(5, 513), padded(small, 64 * 1024 + 1, "x"))) {
            error(upload(access, small, bad, key), 422, "VALIDATION_FAILED", false);
        }
        assertThat(jdbc.queryForObject("SELECT count(*) FROM idempotency_keys WHERE user_id=?", Integer.class, owner))
                .isZero();
    }
}
