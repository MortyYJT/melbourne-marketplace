package com.melbournemarketplace.app;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.melbournemarketplace.app.CommandClaims.Conflict;
import com.melbournemarketplace.common.CommandReceipts;
import com.melbournemarketplace.common.CommandReceipts.Key;
import com.melbournemarketplace.common.CommandReceipts.Receipt;
import com.melbournemarketplace.common.Ids;
import com.melbournemarketplace.common.Outbox;
import com.melbournemarketplace.listing.DraftListings;
import com.melbournemarketplace.trade.OfferSubmissions;
import java.time.Duration;
import java.time.Instant;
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
final class OfferSubmission {
    record Result(UUID offerId, String status, int currentRound, long version, Instant expiresAt) {
        Result(UUID id, Instant deadline) {
            this(id, "PENDING_SELLER", 1, 1, deadline);
        }
    }

    private final CommandClaims claims;
    private final CommandReceipts receipts;
    private final DraftListings listings;
    private final OfferSubmissions offers;
    private final Outbox outbox;
    private final ObjectMapper json;
    private final TransactionTemplate transaction;

    OfferSubmission(CommandClaims claims, CommandReceipts receipts, DraftListings listings,
                    OfferSubmissions offers, Outbox outbox, ObjectMapper json, PlatformTransactionManager manager) {
        this.claims = claims;
        this.receipts = receipts;
        this.listings = listings;
        this.offers = offers;
        this.outbox = outbox;
        this.json = json;
        this.transaction = new TransactionTemplate(manager);
        transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    Result submit(UUID buyer, String requestKey, UUID listing, OfferRequest request, String correlationId) {
        var key = new Key(buyer, "submitOffer", requestKey);
        var path = ListingController.PATH + "/" + listing + "/offers";
        var hash = CommandClaims.digest(json, List.of("POST", path, buyer, request));
        var grant = transaction.execute(tx -> claims.acquire(key, hash));
        if (grant.completed() != null) return replay(grant.completed(), buyer, listing, request);

        try {
            return transaction.execute(tx -> {
                claims.verify(key, hash, grant.token());
                var result = save(buyer, listing, request, correlationId);
                if (receipts.complete(key, hash, grant.token(), result.offerId(), 201,
                        json.valueToTree(result).toString()) != 1) throw CommandClaims.busy();
                return result;
            });
        } catch (RuntimeException failure) {
            transaction.executeWithoutResult(tx -> receipts.release(key, grant.token()));
            throw failure;
        }
    }

    private Result save(UUID buyer, UUID listing, OfferRequest request, String correlationId) {
        var item = listings.lockForOffer(listing).orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
        if (item.sellerId().equals(buyer)) throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        if (item.activeTradeId() != null || item.status().equals("RESERVED")) {
            throw new Conflict("LISTING_OCCUPIED", "The listing is reserved.", false);
        }
        if (!item.status().equals("AVAILABLE")) throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        if (item.contentVersion() != request.expectedContentVersion()) {
            throw new Conflict("STALE_VERSION", "Reload the listing before submitting.", false);
        }

        var waiting = offers.lockWaiting(listing, buyer);
        var price = listings.price(listing, item.contentVersion());
        var now = listings.decisionTime();
        if (!now.isBefore(item.expiresAt())) {
            throw new Conflict("DEADLINE_PASSED", "The listing has expired.", false);
        }
        if (price.mode().equals("NEGOTIABLE") ? request.amountCents() <= 0 : request.amountCents() != price.cents()) {
            throw DraftRequest.invalid();
        }
        if (waiting.isPresent()) {
            var ended = offers.expire(waiting.get(), now).orElseThrow(() ->
                    new Conflict("ACTIVE_OFFER_EXISTS", "An offer is already pending.", false));
            outbox.offerExpired(ended.id(), ended.version(), ended.currentRound(), buyer, item.sellerId(),
                    correlationId, now);
        }

        var id = Ids.newId();
        var deadline = now.plus(Duration.ofHours(72));
        offers.submit(id, listing, item.contentVersion(), buyer, item.sellerId(), request.amountCents(),
                request.message(), now, deadline);
        outbox.offerSubmitted(Ids.newId(), id, item.sellerId(), correlationId, now);
        return new Result(id, deadline);
    }

    private Result replay(Receipt receipt, UUID buyer, UUID listing, OfferRequest request) {
        if (receipt.responseCode() != 201 || receipt.responseBody() == null || receipt.resourceId() == null) {
            throw new DataRetrievalFailureException("Incomplete offer receipt.");
        }
        try {
            var body = json.readTree(receipt.responseBody());
            var result = json.treeToValue(body, Result.class);
            if (result != null && result.expiresAt() != null
                    && result.equals(new Result(receipt.resourceId(), result.expiresAt()))
                    && body.equals(json.readTree(json.writeValueAsString(result)))
                    && offers.submittedBy(result.offerId(), listing, request.expectedContentVersion(),
                            buyer, request.amountCents(), request.message())) return result;
        } catch (JsonProcessingException failure) {
            throw new DataRetrievalFailureException("Invalid offer receipt.", failure);
        }
        throw new DataRetrievalFailureException("Inconsistent offer receipt.");
    }
}
