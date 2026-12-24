package com.melbournemarketplace.app;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.melbournemarketplace.common.CommandReceipts;
import com.melbournemarketplace.common.CommandReceipts.Key;
import com.melbournemarketplace.common.CommandReceipts.Receipt;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.function.Predicate;
import java.util.function.Supplier;
import org.springframework.dao.DataRetrievalFailureException;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

@Component
final class OfferReceipts {
    record Result(UUID offerId, String status, int currentRound, long version, Instant expiresAt) {
        int responseCode() {
            return switch (status) {
                case "PENDING_BUYER", "PENDING_SELLER" -> 201;
                case "EXPIRED" -> 409;
                default -> 200;
            };
        }
    }

    private final CommandClaims claims;
    private final CommandReceipts receipts;
    private final ObjectMapper json;
    private final TransactionTemplate transaction;

    OfferReceipts(CommandClaims claims, CommandReceipts receipts, ObjectMapper json, PlatformTransactionManager manager) {
        this.claims = claims;
        this.receipts = receipts;
        this.json = json;
        this.transaction = new TransactionTemplate(manager);
        transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    Result execute(Key key, String path, Object request, Supplier<Result> change, Predicate<Result> matches) {
        var hash = CommandClaims.digest(json, List.of("POST", path, key.userId(), request));
        var grant = transaction.execute(tx -> claims.acquire(key, hash));
        if (grant.completed() != null) return replay(grant.completed(), matches);

        try {
            return transaction.execute(tx -> {
                claims.verify(key, hash, grant.token());
                var result = change.get();
                if (receipts.complete(key, hash, grant.token(), result.offerId(), result.responseCode(),
                        json.valueToTree(result).toString()) != 1) throw CommandClaims.busy();
                return result;
            });
        } catch (RuntimeException failure) {
            transaction.executeWithoutResult(tx -> receipts.release(key, grant.token()));
            throw failure;
        }
    }

    private Result replay(Receipt receipt, Predicate<Result> matches) {
        if (receipt.responseBody() == null || receipt.resourceId() == null) {
            throw new DataRetrievalFailureException("Incomplete offer receipt.");
        }
        try {
            var body = json.readTree(receipt.responseBody());
            var result = json.treeToValue(body, Result.class);
            if (result != null && result.status() != null && result.expiresAt() != null
                    && receipt.resourceId().equals(result.offerId()) && receipt.responseCode() == result.responseCode()
                    && body.equals(json.readTree(json.writeValueAsString(result))) && matches.test(result)) return result;
        } catch (JsonProcessingException failure) {
            throw new DataRetrievalFailureException("Invalid offer receipt.", failure);
        }
        throw new DataRetrievalFailureException("Inconsistent offer receipt.");
    }
}
