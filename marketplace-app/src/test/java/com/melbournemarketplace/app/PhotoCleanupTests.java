package com.melbournemarketplace.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;

import com.melbournemarketplace.listing.DraftListings;
import java.sql.Timestamp;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"spring.flyway.schemas=retention", "spring.datasource.hikari.schema=retention"})
class PhotoCleanupTests extends PrivatePhotoSupport {
    @Autowired PhotoCleanup cleanup;
    @MockitoSpyBean DraftListings clock;

    @Test
    void aFailingCommitLeavesTheObjectAndDoesNotStarveLaterFiles() throws Exception {
        var id = uploadReady();
        age(id);
        jdbc.execute("""
                CREATE FUNCTION reject_claim() RETURNS trigger LANGUAGE plpgsql AS $$
                BEGIN RAISE EXCEPTION 'reject image claim' USING ERRCODE='23514'; END; $$
                """);
        jdbc.execute("""
                CREATE CONSTRAINT TRIGGER reject_claim AFTER UPDATE OF image_status ON photos
                DEFERRABLE INITIALLY DEFERRED FOR EACH ROW WHEN (NEW.image_status='DELETING')
                EXECUTE FUNCTION reject_claim()
                """);
        try {
            assertThat(cleanup.run(1).failed()).isOne();
            assertThat(status(id)).isEqualTo("READY/READY");
            assertThat(objects(id)).hasSize(2);
            assertThat(cleanup.run(1).deleted()).isOne();
            assertThat(status(id)).isEqualTo("READY/DELETED");
            assertThat(objects(id)).hasSize(1);
        } finally {
            jdbc.execute("DROP TRIGGER reject_claim ON photos");
            jdbc.execute("DROP FUNCTION reject_claim()");
            cleanup.run(2);
        }
        assertThat(status(id)).isEqualTo("DELETED/DELETED");
    }

    @Test
    void temporaryAndHistoricalDeadlinesAreInclusiveAtTheExactMicrosecond() throws Exception {
        var temporary = uploadReady();
        var historical = uploadReady();
        var boundary = clock.decisionTime().plus(Duration.ofHours(1));
        var last = boundary.minus(Duration.ofDays(60));
        for (var id : List.of(temporary, historical)) {
            var ready = id.equals(temporary) ? boundary.minus(Duration.ofHours(24)) : last.minus(Duration.ofDays(100));
            jdbc.update("UPDATE photos SET ready_at=?,image_cleanup_at=now(),thumb_cleanup_at=now() WHERE id=?",
                    Timestamp.from(ready), id);
        }
        pastUse(historical, Timestamp.from(last.minus(Duration.ofDays(60))), 1);
        pastUse(historical, Timestamp.from(last), 1);
        doReturn(boundary.minusNanos(1000)).when(clock).decisionTime();
        assertThat(cleanup.run(4).deleted()).isZero();
        for (var id : List.of(temporary, historical)) {
            assertThat(objects(id)).hasSize(2);
            assertThat(jdbc.queryForObject("""
                    SELECT image_cleanup_at=? AND thumb_cleanup_at=? FROM photos WHERE id=?
                    """, Boolean.class, Timestamp.from(boundary), Timestamp.from(boundary), id)).isTrue();
            jdbc.update("UPDATE photos SET image_cleanup_at=now(),thumb_cleanup_at=now() WHERE id=?", id);
        }
        doReturn(boundary).when(clock).decisionTime();
        assertThat(cleanup.run(4).deleted()).isEqualTo(4);
        assertThat(objects(temporary)).isEmpty();
        assertThat(objects(historical)).isEmpty();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM listing_version_images WHERE photo_id=?",
                Integer.class, historical)).isEqualTo(2);
    }

    @Test
    void anOldOfferOnlyProtectsTheThumbnailAtItsOwnFirstPosition() throws Exception {
        var cover = uploadReady();
        var other = uploadReady();
        var stamp = Timestamp.from(clock.decisionTime().minus(Duration.ofDays(90)));
        var listing = pastUse(cover, stamp, 1);
        jdbc.update("INSERT INTO listing_version_images VALUES (?,1,?,2,?)", listing, other, stamp);
        pastUse(cover, stamp, 2);
        var buyer = UUID.fromString(new AuthHttp(port, json).register().required("userId").asText());
        jdbc.update("""
                WITH inserted AS (
                    INSERT INTO offers(id,listing_id,listing_version_no,buyer_id,seller_id,status,expires_at)
                    VALUES (gen_random_uuid(),?,1,?,?,'REJECTED',now()+interval '1 day') RETURNING *
                )
                INSERT INTO offer_rounds(offer_id,actor_id,round_no,action,amount_cents,expires_at)
                SELECT id,buyer_id,1,'SUBMIT',75,expires_at FROM inserted
                """, listing, buyer, owner);
        age(cover);
        age(other);
        assertThat(cleanup.run(4).deleted()).isEqualTo(3);
        assertThat(status(cover)).isEqualTo("DELETED/READY");
        assertThat(status(other)).isEqualTo("DELETED/DELETED");
        assertThat(objects(cover)).hasSize(1);
        assertThat(objects(other)).isEmpty();
    }

    private UUID pastUse(UUID photo, Timestamp stamp, int position) {
        var listing = UUID.randomUUID();
        jdbc.update("""
                WITH item AS (
                    INSERT INTO listings(id,seller_id,status,content_version) VALUES (?,?,'DRAFT',2) RETURNING id
                )
                INSERT INTO listing_versions(listing_id,version_no) SELECT id,n FROM item CROSS JOIN generate_series(1,2) n
                """, listing, owner);
        jdbc.update("INSERT INTO listing_version_images VALUES (?,1,?,?,?)", listing, photo, position, stamp);
        return listing;
    }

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
