package com.melbournemarketplace.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"spring.flyway.schemas=retention", "spring.datasource.hikari.schema=retention"})
class PhotoCleanupTests extends PrivatePhotoSupport {
    @Autowired PhotoCleanup cleanup;

    @Test
    void claimIsCommittedBeforeEachDeleteAndLostRepliesDoNotBlockTheOtherVariant() throws Exception {
        UUID id = uploadReady();
        age(id);
        var lost = new AtomicBoolean();
        doAnswer(invocation -> {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            String object = invocation.getArgument(0);
            assertThat(jdbc.queryForObject("""
                    SELECT EXISTS (SELECT FROM photos WHERE id=? AND
                        ((object_key=? AND image_status='DELETING') OR (thumb_key=? AND thumb_status='DELETING')))
                    """, Boolean.class, id, object, object)).isTrue();
            invocation.callRealMethod();
            if (object.startsWith("images/") && lost.compareAndSet(false, true)) throw PhotoStore.unavailable();
            return null;
        }).when(store).delete(anyString());

        var batch = cleanup.run(2);
        assertThat(batch.deleted()).isOne();
        assertThat(batch.failed()).isOne();
        assertThat(status(id)).isEqualTo("DELETING/DELETED");
        assertThat(objects(id)).isEmpty();
        error(post(access, "{\"photoIds\":[\"" + id + "\"]}", key), 422, "VALIDATION_FAILED", false);
        jdbc.update("UPDATE photos SET image_cleanup_at=now() WHERE id=?", id);
        assertThat(cleanup.run(1).deleted()).isOne();
        assertThat(status(id)).isEqualTo("DELETED/DELETED");
        assertThat(objects(id)).isEmpty();
    }

    @Test
    void earlyCandidatesAndCurrentReferencesStayPrivateAndDoNotStarveAnExpiredPhoto() throws Exception {
        var early = uploadReady();
        var current = uploadReady();
        var due = uploadReady();
        created("{\"photoIds\":[\"" + current + "\"]}", UUID.randomUUID().toString());
        age(current);
        jdbc.update("""
                UPDATE photos SET image_cleanup_at=now()-interval '3 days', thumb_cleanup_at=now()-interval '3 days'
                WHERE id=?
                """, early);
        age(due);
        for (int i = 0; i < 6; i++) cleanup.run(1);
        assertThat(status(early)).isEqualTo("READY/READY");
        assertThat(status(current)).isEqualTo("READY/READY");
        assertThat(objects(early)).hasSize(2);
        assertThat(objects(current)).hasSize(2);
        assertThat(status(due)).isEqualTo("DELETED/DELETED");
        assertThat(objects(due)).isEmpty();
    }

    @Test
    void noAmbientTransactionMayEncloseADelete(@Autowired TransactionTemplate transaction) {
        assertThatThrownBy(() -> transaction.executeWithoutResult(tx -> cleanup.run(1)))
                .isInstanceOf(org.springframework.transaction.IllegalTransactionStateException.class);
        assertThatThrownBy(() -> cleanup.run(0)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> cleanup.run(101)).isInstanceOf(IllegalArgumentException.class);
    }

    private UUID uploadReady() throws Exception {
        return UUID.fromString(api.expect(upload(access, jpeg(23, 23), jpeg(10, 10),
                UUID.randomUUID().toString()), 201).required("photoId").asText());
    }

    private void age(UUID id) {
        jdbc.update("""
                UPDATE photos SET ready_at=now()-interval '25 hours',
                    image_cleanup_at=now()-interval '1 hour',thumb_cleanup_at=now()-interval '1 hour'
                WHERE id=?
                """, id);
    }

    private String status(UUID id) {
        return jdbc.queryForObject("SELECT image_status||'/'||thumb_status FROM photos WHERE id=?", String.class, id);
    }

    private List<String> objects(UUID id) {
        var keys = jdbc.queryForList("""
                SELECT unnest(ARRAY[object_key,thumb_key]) FROM photos WHERE id=?
                """, String.class, id);
        return storage.listObjectsV2(b -> b.bucket(BUCKET)).contents().stream()
                .map(object -> object.key()).filter(keys::contains).toList();
    }
}
