package com.melbournemarketplace.app;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.melbournemarketplace.common.CommandReceipts;
import com.melbournemarketplace.common.CommandReceipts.Key;
import com.melbournemarketplace.listing.Draft;
import com.melbournemarketplace.listing.DraftListings;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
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
final class ListingCommands {
    private final CommandReceipts receipts;
    private final CommandClaims claims;
    private final DraftListings listings;
    private final DraftVersions versions;
    private final ListingClock clock;
    private final ListingWithdrawal withdrawal;
    private final ObjectMapper json;
    private final TransactionTemplate transaction;

    ListingCommands(CommandReceipts receipts, CommandClaims claims, DraftListings listings, DraftVersions versions,
                    ListingClock clock, ListingWithdrawal withdrawal, ObjectMapper json, PlatformTransactionManager manager) {
        this.receipts = receipts;
        this.claims = claims;
        this.listings = listings;
        this.versions = versions;
        this.clock = clock;
        this.withdrawal = withdrawal;
        this.json = json;
        this.transaction = new TransactionTemplate(manager);
        transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    record Result(UUID listingId, String status, long contentVersion, long readVersion, Instant expiresAt) {
        Result(UUID id, String status, long contentVersion, long readVersion) {
            this(id, status, contentVersion, readVersion, null);
        }

        Result(UUID id) {
            this(id, "DRAFT", 1, 1);
        }
    }

    record Target(UUID id, long expectedVersion, String correlationId) {}
    record Claim(Key key, UUID token, Draft draft, Target target, Result replay) {}

    Result create(UUID seller, String requestKey, Draft draft) {
        return execute(claim(seller, requestKey, draft));
    }

    Result edit(UUID seller, String requestKey, UUID id, DraftRequest.Patch patch, String correlationId) {
        var target = new Target(id, patch.expectedVersion(), correlationId);
        return execute(claim(seller, requestKey, patch.fields(), target));
    }

    Result transition(UUID seller, String requestKey, String action, Target target) {
        var operation = action.equals("mark-sold") ? "markSold" : action;
        return execute(claim(new Key(seller, operation, requestKey), null, target));
    }

    Claim claim(UUID seller, String requestKey, Draft draft) {
        return claim(seller, requestKey, draft, null);
    }

    Claim claim(UUID seller, String requestKey, Draft draft, Target target) {
        return claim(new Key(seller, target == null ? "createListing" : "editListing", requestKey), draft, target);
    }

    private Claim claim(Key key, Draft draft, Target target) {
        var hash = digest(key, draft, target);
        return transaction.execute(tx -> {
            if (target != null && !listings.ownedBy(target.id(), key.userId())) {
                throw new ResponseStatusException(HttpStatus.NOT_FOUND);
            }
            var grant = claims.acquire(key, hash);
            var replay = grant.completed() == null ? null : replay(key, grant.completed(), target);
            return new Claim(key, grant.token(), draft, target, replay);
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
        var hash = digest(key, draft, claim.target());
        claims.verify(key, hash, claim.token());

        var result = switch (key.operation()) {
            case "createListing" -> versions.create(key.userId(), draft);
            case "editListing" -> versions.edit(key.userId(), claim.target(), draft);
            case "publish", "renew" -> clock.reset(key.userId(), claim.target(), key.operation().equals("renew"));
            case "unpublish" -> withdrawal.unpublish(key.userId(), claim.target());
            case "markSold" -> withdrawal.markSold(key.userId(), claim.target());
            default -> throw new IllegalStateException("Unknown listing operation.");
        };
        int code = claim.target() == null ? 201 : 200;
        if (receipts.complete(key, hash, claim.token(), result.listingId(), code,
                json.valueToTree(result).toString()) != 1) throw CommandClaims.busy();
        return result;
    }

    private Result replay(Key key, CommandReceipts.Receipt receipt, Target target) {
        if (receipt.responseBody() == null || receipt.responseCode() != (target == null ? 201 : 200)) {
            throw new DataRetrievalFailureException("Incomplete listing receipt.");
        }
        try {
            var body = json.readTree(receipt.responseBody());
            var result = json.treeToValue(body, Result.class);
            if (result != null && receipt.resourceId() != null && receipt.resourceId().equals(result.listingId())
                    && body.equals(json.readTree(json.writeValueAsString(result)))) {
                if (target == null && result.equals(new Result(receipt.resourceId()))
                        && listings.ownedBy(result.listingId(), key.userId())) return result;
                if (target != null && matches(result, target, key.operation())) return result;
            }
        } catch (JsonProcessingException failure) {
            throw new DataRetrievalFailureException("Invalid listing receipt.", failure);
        }
        throw new DataRetrievalFailureException("Inconsistent listing receipt.");
    }

    private boolean matches(Result result, Target target, String operation) {
        if (!target.id().equals(result.listingId()) || result.readVersion() < 1 || result.contentVersion() < 1) {
            return false;
        }
        if (operation.equals("editListing")) {
            return result.expiresAt() == null && ("DRAFT".equals(result.status()) || "OFFLINE".equals(result.status()))
                    && (result.contentVersion() == target.expectedVersion()
                        || result.contentVersion() - 1 == target.expectedVersion());
        }
        if (result.readVersion() - 1 != target.expectedVersion()) return false;
        return switch (operation) {
            case "unpublish" -> result.expiresAt() == null && "OFFLINE".equals(result.status());
            case "markSold" -> result.expiresAt() == null && "SOLD".equals(result.status());
            default -> "AVAILABLE".equals(result.status()) && result.expiresAt() != null;
        };
    }

    private String digest(Key key, Draft draft, Target target) {
        // Keep existing creation and sparse edit digests stable.
        String path = ListingController.PATH;
        if (target != null) path += "/" + target.id();
        var parts = switch (key.operation()) {
            case "createListing" -> List.of("POST", path, key.userId(), draft);
            case "editListing" -> List.of("PATCH", path, key.userId(), target.expectedVersion(), draft);
            case "publish", "renew", "unpublish", "markSold" -> {
                String action = key.operation().equals("markSold") ? "mark-sold" : key.operation();
                yield List.of("POST", path + "/" + action, key.userId(), target.expectedVersion());
            }
            default -> throw new IllegalStateException("Unknown listing operation.");
        };
        try {
            byte[] bytes = json.writeValueAsBytes(parts);
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (JsonProcessingException | NoSuchAlgorithmException failure) {
            throw new IllegalStateException(failure);
        }
    }
}
