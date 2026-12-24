package com.melbournemarketplace.app;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.melbournemarketplace.common.CommandReceipts;
import com.melbournemarketplace.common.CommandReceipts.Key;
import com.melbournemarketplace.common.Ids;
import com.melbournemarketplace.listing.Draft;
import com.melbournemarketplace.listing.DraftListings;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import org.springframework.dao.DataRetrievalFailureException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

@Service
final class DraftCreation {
    private final CommandReceipts receipts;
    private final DraftListings listings;
    private final ObjectMapper json;
    private final TransactionTemplate transaction;

    DraftCreation(CommandReceipts receipts, DraftListings listings, ObjectMapper json, PlatformTransactionManager manager) {
        this.receipts = receipts;
        this.listings = listings;
        this.json = json;
        this.transaction = new TransactionTemplate(manager);
        transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    record Result(UUID listingId, String status, long contentVersion, long readVersion) {
        Result(UUID id) {
            this(id, "DRAFT", 1, 1);
        }
    }

    record Claim(Key key, UUID token, Draft draft, Result replay) {}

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
        var claim = claim(seller, requestKey, draft);
        if (claim.replay() != null) return claim.replay();
        return execute(claim);
    }

    Claim claim(UUID seller, String requestKey, Draft draft) {
        var key = new Key(seller, "createListing", requestKey);
        var hash = digest(key, draft);
        var token = UUID.randomUUID();
        return transaction.execute(tx -> {
            // Read the committed lease without waiting on a running business transaction.
            var found = receipts.find(key);
            if (found.isEmpty()) {
                if (receipts.insert(key, hash, token) == 1) return new Claim(key, token, draft, null);
                found = receipts.find(key);
            }
            var row = found.orElseThrow(this::busy);
            if (!hash.equals(row.requestHash())) {
                throw new Conflict("IDEMPOTENCY_KEY_REUSED", "Use a new key for a different request.", false);
            }
            if (row.status().equals("COMPLETED")) {
                return new Claim(key, null, draft, replay(seller, row));
            }
            // Expiry is not permission to wait behind a transaction that is still writing.
            if (row.leaseUntil().isAfter(receipts.now()) || receipts.tryLock(key).isEmpty()) throw busy();
            if (receipts.reclaim(key, hash, token) != 1) throw busy();
            return new Claim(key, token, draft, null);
        });
    }

    Result execute(Claim claim) {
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
        var hash = digest(key, draft);
        var row = receipts.lock(key).orElseThrow(this::busy);
        if (!"IN_PROGRESS".equals(row.status()) || !row.claimToken().equals(claim.token())
                || !hash.equals(row.requestHash()) || !row.leaseUntil().isAfter(receipts.now())) throw busy();

        var id = Ids.newId();
        listings.create(id, key.userId());
        if (draft.categoryId() != null && listings.lockCategory(draft.categoryId()).isEmpty()) throw DraftRequest.invalid();
        if (draft.suburbId() != null && listings.lockSuburb(draft.suburbId()).isEmpty()) throw DraftRequest.invalid();
        listings.firstVersion(id, draft);
        var photos = draft.photoIds();
        if (!photos.isEmpty()) {
            if (listings.lockPhotos(key.userId(), photos).size() != photos.size()
                    || listings.retainReadyPhotos(key.userId(), photos) != photos.size()) throw DraftRequest.invalid();
            for (int i = 0; i < photos.size(); i++) listings.bind(id, photos.get(i), i + 1);
        }

        var result = new Result(id);
        if (receipts.complete(key, hash, claim.token(), id, 201, json.valueToTree(result).toString()) != 1) throw busy();
        return result;
    }

    private Result replay(UUID seller, CommandReceipts.Receipt receipt) {
        var result = new Result(receipt.resourceId());
        try {
            if (receipt.responseCode() == 201 && receipt.responseBody() != null
                    && listings.ownedBy(result.listingId(), seller)
                    && json.readTree(receipt.responseBody()).equals(json.readTree(json.writeValueAsString(result)))) {
                return result;
            }
        } catch (JsonProcessingException failure) {
            throw new DataRetrievalFailureException("Invalid draft receipt.", failure);
        }
        throw new DataRetrievalFailureException("Inconsistent draft receipt.");
    }

    private String digest(Key key, Draft draft) {
        // The typed record gives a stable field order. This creation route has no expected version or path ID.
        try {
            byte[] bytes = json.writeValueAsBytes(List.of("POST", DraftController.PATH, key.userId(), draft));
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (JsonProcessingException | NoSuchAlgorithmException failure) {
            throw new IllegalStateException(failure);
        }
    }
}
