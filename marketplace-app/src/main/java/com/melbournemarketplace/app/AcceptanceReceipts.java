package com.melbournemarketplace.app;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.melbournemarketplace.common.CommandReceipts;
import com.melbournemarketplace.common.CommandReceipts.Key;
import com.melbournemarketplace.common.CommandReceipts.Receipt;
import com.melbournemarketplace.trade.Reservations;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.function.Supplier;
import org.springframework.dao.DataRetrievalFailureException;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

@Component
final class AcceptanceReceipts {
    record Result(UUID tradeId, String status, long version, Instant reservationDueAt) {
        Result(UUID trade, Instant due) {
            this(trade, "PENDING_CONFIRMATION", 1, due);
        }
    }

    enum Rejection {
        STALE_VERSION, LISTING_OCCUPIED, LISTING_NOT_AVAILABLE, OFFER_ENDED, NOT_YOUR_TURN,
        DEADLINE_PASSED, VALIDATION_FAILED
    }

    record Decision(Result accepted, Rejection rejected) {
        static Decision reject(Rejection reason) { return new Decision(null, reason); }
        int code() { return accepted != null ? 201 : rejected == Rejection.VALIDATION_FAILED ? 422 : 409; }

        Result afterCommit() {
            if (accepted != null) return accepted;
            if (rejected == Rejection.VALIDATION_FAILED) throw DraftRequest.invalid();
            throw new CommandClaims.Conflict(rejected.name(), "Reload the listing and offer before accepting.", false);
        }
    }

    private final CommandClaims claims;
    private final CommandReceipts receipts;
    private final Reservations reservations;
    private final ObjectMapper json;
    private final TransactionTemplate transaction;

    AcceptanceReceipts(CommandClaims claims, CommandReceipts receipts, Reservations reservations,
                       ObjectMapper json, PlatformTransactionManager manager) {
        this.claims = claims;
        this.receipts = receipts;
        this.reservations = reservations;
        this.json = json;
        transaction = new TransactionTemplate(manager);
        transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    Result execute(UUID seller, UUID offer, String requestKey, AcceptanceRequest request, Supplier<Decision> select) {
        var key = new Key(seller, "accept", requestKey);
        var path = OfferController.PATH + "/" + offer + "/accept";
        var hash = CommandClaims.digest(json, List.of("POST", path, seller, request));
        var grant = transaction.execute(tx -> claims.acquire(key, hash));
        if (grant.completed() != null) return replay(grant.completed(), seller, offer, request).afterCommit();

        Decision decision;
        try {
            decision = transaction.execute(tx -> {
                claims.verify(key, hash, grant.token());
                var outcome = select.get();
                var resource = outcome.accepted() == null ? offer : outcome.accepted().tradeId();
                var body = outcome.accepted() == null ? json.createObjectNode().put("code", outcome.rejected().name())
                        : json.valueToTree(outcome.accepted());
                if (receipts.complete(key, hash, grant.token(), resource, outcome.code(), body.toString()) != 1) {
                    throw CommandClaims.busy();
                }
                return outcome;
            });
        } catch (RuntimeException failure) {
            transaction.executeWithoutResult(tx -> receipts.release(key, grant.token()));
            throw failure;
        }
        return decision.afterCommit();
    }

    private Decision replay(Receipt row, UUID seller, UUID offer, AcceptanceRequest request) {
        if (row.responseBody() == null || row.resourceId() == null) {
            throw new DataRetrievalFailureException("Incomplete acceptance receipt.");
        }
        try {
            var body = json.readTree(row.responseBody());
            if (row.responseCode() == 201) {
                var result = json.treeToValue(body, Result.class);
                if (result != null && result.reservationDueAt() != null
                        && result.equals(new Result(row.resourceId(), result.reservationDueAt()))
                        && body.equals(json.readTree(json.writeValueAsString(result)))
                        && reservations.belongsTo(result.tradeId(), offer, seller, request.expectedRound(),
                                request.expectedContentVersion())) return new Decision(result, null);
            } else if (offer.equals(row.resourceId()) && body.size() == 1) {
                var outcome = Decision.reject(Rejection.valueOf(body.path("code").asText()));
                if (outcome.code() == row.responseCode()) return outcome;
            }
        } catch (JsonProcessingException | IllegalArgumentException failure) {
            throw new DataRetrievalFailureException("Invalid acceptance receipt.", failure);
        }
        throw new DataRetrievalFailureException("Inconsistent acceptance receipt.");
    }
}
