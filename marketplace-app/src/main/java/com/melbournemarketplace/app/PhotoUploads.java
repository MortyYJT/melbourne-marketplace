package com.melbournemarketplace.app;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.melbournemarketplace.common.CommandReceipts;
import com.melbournemarketplace.common.CommandReceipts.Key;
import com.melbournemarketplace.common.Ids;
import com.melbournemarketplace.listing.Jpeg;
import com.melbournemarketplace.listing.Photos;
import com.melbournemarketplace.listing.Photos.Upload;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

@Service
final class PhotoUploads {
    record Result(UUID photoId, String status) {}
    private record Attempt(Upload photo, UUID token) {}

    private final Photos photos;
    private final PhotoStore store;
    private final CommandClaims claims;
    private final CommandReceipts receipts;
    private final ObjectMapper json;
    private final TransactionTemplate transaction;
    private final int unboundHours;

    PhotoUploads(Photos photos, PhotoStore store, CommandClaims claims, CommandReceipts receipts, ObjectMapper json,
                 PlatformTransactionManager manager, @Value("${marketplace.photos.unbound-hours:24}") int unboundHours) {
        this.photos = photos;
        this.store = store;
        this.claims = claims;
        this.receipts = receipts;
        this.json = json;
        this.transaction = new TransactionTemplate(manager);
        transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        if (unboundHours < 1) throw new IllegalArgumentException("Unbound photo retention must be positive.");
        this.unboundHours = unboundHours;
    }

    Result upload(UUID owner, String requestKey, byte[] imageBytes, byte[] thumbBytes) {
        var image = Jpeg.sanitize(imageBytes, Jpeg.Variant.IMAGE);
        var thumb = Jpeg.sanitize(thumbBytes, Jpeg.Variant.THUMB);
        store.requireConfigured();
        var key = new Key(owner, "uploadPhoto", requestKey);
        var hash = digest(owner, imageBytes, thumbBytes);
        var attempt = transaction.execute(tx -> begin(key, hash, image));
        var photo = attempt.photo();
        var result = new Result(photo.id(), "READY");
        if (attempt.token() == null) return result;

        try {
            // No database lock spans an object store call. Never delete an object on an ambiguous failure.
            store.put(photo.objectKey(), image.bytes());
            store.put(photo.thumbKey(), thumb.bytes());
            transaction.executeWithoutResult(tx -> {
                claims.verify(key, hash, attempt.token());
                if (photos.ready(owner, requestKey, photo, unboundHours) != 1) throw CommandClaims.busy();
                complete(key, hash, attempt.token(), result);
            });
            return result;
        } catch (RuntimeException failure) {
            transaction.executeWithoutResult(tx -> receipts.release(key, attempt.token()));
            throw failure;
        }
    }

    private Attempt begin(Key key, String hash, Jpeg image) {
        var grant = claims.acquire(key, hash);
        var existing = photos.lock(key.userId(), key.requestKey());
        if (existing.isEmpty()) {
            if (grant.completed() != null) throw PhotoStore.unavailable();
            var photo = new Upload(Ids.newId(), "images/" + UUID.randomUUID(), "thumbs/" + UUID.randomUUID(),
                    hash, "UPLOADING", "UPLOADING");
            photos.register(key.userId(), key.requestKey(), photo, image.bytes().length, image.width(), image.height());
            return new Attempt(photo, grant.token());
        }
        var photo = existing.get();
        if (!photo.requestHash().equals(hash)) {
            throw new CommandClaims.Conflict("IDEMPOTENCY_KEY_REUSED", "Use a new key for a different request.", false);
        }
        if (photo.imageStatus().equals("READY") && photo.thumbStatus().equals("READY")) {
            var result = new Result(photo.id(), "READY");
            if (grant.completed() == null) {
                // The unique photo registration may outlive the completed command receipt.
                complete(key, hash, grant.token(), result);
            } else {
                checkReceipt(grant.completed(), result);
            }
            return new Attempt(photo, null);
        }
        if (grant.completed() != null || !photo.imageStatus().equals("UPLOADING")
                || !photo.thumbStatus().equals("UPLOADING")) throw PhotoStore.unavailable();
        return new Attempt(photo, grant.token());
    }

    private void checkReceipt(CommandReceipts.Receipt receipt, Result result) {
        try {
            if (receipt.responseCode() != 201 || !result.photoId().equals(receipt.resourceId())
                    || receipt.responseBody() == null
                    || !json.readTree(receipt.responseBody()).equals(json.readTree(json.writeValueAsString(result)))) {
                throw PhotoStore.unavailable();
            }
        } catch (JsonProcessingException invalid) {
            throw PhotoStore.unavailable();
        }
    }

    private void complete(Key key, String hash, UUID token, Result result) {
        if (receipts.complete(key, hash, token, result.photoId(), 201, json.valueToTree(result).toString()) != 1) {
            throw CommandClaims.busy();
        }
    }

    private String digest(UUID owner, byte[] image, byte[] thumb) {
        // Frame the original files in field order, independent of filenames, MIME headers and multipart boundaries.
        try {
            var digest = MessageDigest.getInstance("SHA-256");
            digest.update(("POST " + PhotoController.PATH + " " + owner).getBytes(StandardCharsets.US_ASCII));
            digest.update(ByteBuffer.allocate(Integer.BYTES).putInt(image.length).array());
            digest.update(image);
            return HexFormat.of().formatHex(digest.digest(thumb));
        } catch (NoSuchAlgorithmException failure) {
            throw new IllegalStateException(failure);
        }
    }
}
