package com.melbournemarketplace.app;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.melbournemarketplace.common.CommandReceipts;
import com.melbournemarketplace.common.CommandReceipts.Key;
import com.melbournemarketplace.listing.Draft;
import com.melbournemarketplace.listing.DraftListings;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import org.springframework.dao.DataRetrievalFailureException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

@Service
final class DraftCommands {
    private final CommandReceipts receipts;
    private final DraftListings listings;
    private final DraftVersions versions;
    private final ObjectMapper json;
    private final TransactionTemplate transaction;

    DraftCommands(CommandReceipts receipts, DraftListings listings, DraftVersions versions,
                  ObjectMapper json, PlatformTransactionManager manager) {
        this.receipts = receipts;
        this.listings = listings;
        this.versions = versions;
        this.json = json;
        this.transaction = new TransactionTemplate(manager);
        transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    record Result(UUID listingId, String status, long contentVersion, long readVersion) {
        Result(UUID id) {
            this(id, "DRAFT", 1, 1);
        }
    }

    record Edit(UUID id, long expectedVersion, String correlationId) {}
    record Claim(Key key, UUID token, Draft draft, Edit edit, Result replay) {}

    static final class Conflict extends RuntimeException {
        final String code;
        final boolean retryable;

        Conflict(String code, String message, boolean retryable) {
            super(message);
            this.code = code;
            this.retryable = retryable;
        }
    }

    private Conflict busy() {
        return new Conflict("REQUEST_IN_PROGRESS", "Retry the same request later.", true);
    }

    Result create(UUID seller, String requestKey, Draft draft) {
        return execute(claim(seller, requestKey, draft));
    }

    Result edit(UUID seller, String requestKey, UUID id, DraftRequest.Patch patch, String correlationId) {
        var target = new Edit(id, patch.expectedVersion(), correlationId);
        return execute(claim(seller, requestKey, patch.fields(), target));
    }

    Claim claim(UUID seller, String requestKey, Draft draft) {
        return claim(seller, requestKey, draft, null);
    }

    Claim claim(UUID seller, String requestKey, Draft draft, Edit edit) {
        var key = new Key(seller, edit == null ? "createListing" : "editListing", requestKey);
        var hash = digest(key, draft, edit);
        var token = UUID.randomUUID();
        return transaction.execute(tx -> {
            if (edit != null && !listings.ownedBy(edit.id(), seller)) {
                throw new ResponseStatusException(HttpStatus.NOT_FOUND);
            }
            // Read the committed lease without waiting on a running business transaction.
            var found = receipts.find(key);
            if (found.isEmpty()) {
                if (receipts.insert(key, hash, token) == 1) return new Claim(key, token, draft, edit, null);
                found = receipts.find(key);
            }
            var row = found.orElseThrow(this::busy);
            if (!hash.equals(row.requestHash())) {
                throw new Conflict("IDEMPOTENCY_KEY_REUSED", "Use a new key for a different request.", false);
            }
            if (row.status().equals("COMPLETED")) {
                return new Claim(key, null, draft, edit, replay(seller, row, edit));
            }
            // Expiry is not permission to wait behind a transaction that is still writing.
            if (row.leaseUntil().isAfter(receipts.now()) || receipts.tryLock(key).isEmpty()) throw busy();
            if (receipts.reclaim(key, hash, token) != 1) throw busy();
            return new Claim(key, token, draft, edit, null);
        });
    }

    Result execute(Claim claim) {
        if (claim.replay() != null) return claim.replay();
        try {
            return transaction.execute(tx -> save(claim));
        } catch (RuntimeException failure) {
            // A lost commit acknowledgement may hide a completed result. Only expire our own live claim.
            transaction.executeWithoutResult(tx -> receipts.release(claim.key(), claim.token()));
            throw failure;
        }
    }

    private Result save(Claim claim) {
        var key = claim.key();
        var draft = claim.draft();
        var hash = digest(key, draft, claim.edit());
        var row = receipts.lock(key).orElseThrow(this::busy);
        if (!"IN_PROGRESS".equals(row.status()) || !row.claimToken().equals(claim.token())
                || !hash.equals(row.requestHash()) || !row.leaseUntil().isAfter(receipts.now())) throw busy();

        var result = claim.edit() == null ? versions.create(key.userId(), draft)
                : versions.edit(key.userId(), claim.edit(), draft);
        int code = claim.edit() == null ? 201 : 200;
        if (receipts.complete(key, hash, claim.token(), result.listingId(), code,
                json.valueToTree(result).toString()) != 1) throw busy();
        return result;
    }

    private Result replay(UUID seller, CommandReceipts.Receipt receipt, Edit edit) {
        if (receipt.responseBody() == null || receipt.responseCode() != (edit == null ? 201 : 200)) {
            throw new DataRetrievalFailureException("Incomplete draft receipt.");
        }
        try {
            var body = json.readTree(receipt.responseBody());
            var result = json.treeToValue(body, Result.class);
            if (result != null && receipt.resourceId() != null && receipt.resourceId().equals(result.listingId())
                    && body.equals(json.readTree(json.writeValueAsString(result)))) {
                if (edit == null && result.equals(new Result(receipt.resourceId()))
                        && listings.ownedBy(result.listingId(), seller)) return result;
                if (edit != null && matchesEdit(result, edit)) return result;
            }
        } catch (JsonProcessingException failure) {
            throw new DataRetrievalFailureException("Invalid draft receipt.", failure);
        }
        throw new DataRetrievalFailureException("Inconsistent draft receipt.");
    }

    private boolean matchesEdit(Result result, Edit edit) {
        long version = result.contentVersion();
        return edit.id().equals(result.listingId()) && result.readVersion() > 0 && version > 0
                && ("DRAFT".equals(result.status()) || "OFFLINE".equals(result.status()))
                && (version == edit.expectedVersion() || version - 1 == edit.expectedVersion());
    }

    private String digest(Key key, Draft draft, Edit edit) {
        // Keep existing POST digests stable. PATCH hashes the sparse input before merging with mutable state.
        var parts = edit == null ? List.of("POST", DraftController.PATH, key.userId(), draft)
                : List.of("PATCH", DraftController.PATH + "/" + edit.id(), key.userId(), edit.expectedVersion(), draft);
        try {
            byte[] bytes = json.writeValueAsBytes(parts);
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (JsonProcessingException | NoSuchAlgorithmException failure) {
            throw new IllegalStateException(failure);
        }
    }
}
