package com.melbournemarketplace.app;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.melbournemarketplace.common.CommandReceipts;
import com.melbournemarketplace.common.CommandReceipts.Key;
import com.melbournemarketplace.common.CommandReceipts.Receipt;
import com.melbournemarketplace.trade.Reservations;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.function.Predicate;
import java.util.function.Supplier;
import org.springframework.dao.DataRetrievalFailureException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

@Component
final class ReservationReceipts {
    @JsonInclude(JsonInclude.Include.NON_NULL)
    record Result(UUID tradeId, String status, long version, Instant reservationDueAt, Instant reservedAt,
                  Instant endedAt, String endReason, Instant completionDueAt, Instant buyerConfirmedAt,
                  Instant sellerConfirmedAt, Instant completedAt) {
        Result(UUID trade, String status, long version, Instant due, Instant reservedAt, Instant endedAt, String reason) {
            this(trade, status, version, due, reservedAt, endedAt, reason, null, null, null, null);
        }

        Result(UUID trade, String status, long version, Instant due, Instant reservedAt) {
            this(trade, status, version, due, reservedAt, null, null);
        }

        boolean withoutReports() {
            return completionDueAt == null && buyerConfirmedAt == null && sellerConfirmedAt == null && completedAt == null;
        }

        boolean matchesReport(boolean buyer) {
            var own = buyer ? buyerConfirmedAt : sellerConfirmedAt;
            var other = buyer ? sellerConfirmedAt : buyerConfirmedAt;
            if (reservedAt == null || completionDueAt == null || own == null || !own.isBefore(completionDueAt)
                    || own.isBefore(reservedAt) || endReason != null) return false;
            if ("PENDING_COMPLETION".equals(status)) return other == null && completedAt == null && endedAt == null;
            return "COMPLETED".equals(status) && other != null && !other.isAfter(own) && !other.isBefore(reservedAt)
                    && own.equals(completedAt) && own.equals(endedAt);
        }

        Result(UUID trade, Instant due) {
            this(trade, "PENDING_CONFIRMATION", 1, due, null);
        }
    }

    enum Rejection {
        STALE_VERSION, LISTING_OCCUPIED, LISTING_NOT_AVAILABLE, OFFER_ENDED, NOT_YOUR_TURN,
        DEADLINE_PASSED, VALIDATION_FAILED, FORBIDDEN, TRADE_NOT_CANCELLABLE, NOT_PENDING_CONFIRMATION,
        TRADE_NOT_RESERVED, ALREADY_REPORTED
    }

    record Decision(Result accepted, Rejection rejected) {
        static Decision reject(Rejection reason) { return new Decision(null, reason); }
        int code() {
            if (accepted != null) return "PENDING_CONFIRMATION".equals(accepted.status()) ? 201 : 200;
            return switch (rejected) {
                case VALIDATION_FAILED -> 422;
                case FORBIDDEN -> 403;
                default -> 409;
            };
        }

        Result afterCommit() {
            if (accepted != null) return accepted;
            if (rejected == Rejection.FORBIDDEN) throw new ResponseStatusException(HttpStatus.FORBIDDEN);
            if (rejected == Rejection.VALIDATION_FAILED) throw DraftRequest.invalid();
            throw new CommandClaims.Conflict(rejected.name(), "Reload the reservation or offer before retrying.", false);
        }
    }

    private final CommandClaims claims;
    private final CommandReceipts receipts;
    private final Reservations reservations;
    private final ObjectMapper json;
    private final TransactionTemplate transaction;

    ReservationReceipts(CommandClaims claims, CommandReceipts receipts, Reservations reservations,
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
        return execute(key, offer, path, request, select, result ->
                result.equals(new Result(result.tradeId(), result.reservationDueAt()))
                && reservations.belongsTo(result.tradeId(), offer, seller, request.expectedRound(),
                        request.expectedContentVersion()));
    }

    Result confirm(UUID buyer, UUID trade, String requestKey, TradeChannels request, Supplier<Decision> confirm) {
        var key = new Key(buyer, "confirmReservation", requestKey);
        var path = TradeController.PATH + "/" + trade + "/confirm-reservation";
        return execute(key, trade, path, request, confirm, result ->
                trade.equals(result.tradeId()) && "RESERVED".equals(result.status())
                && result.version() == request.expectedTradeVersion() + 1 && result.reservedAt() != null
                && result.reservedAt().isBefore(result.reservationDueAt())
                && result.endedAt() == null && result.endReason() == null && result.withoutReports());
    }

    Result end(UUID actor, UUID trade, String requestKey, ReservationEndRequest request, String code,
               Supplier<Decision> end) {
        var key = new Key(actor, request.command(), requestKey);
        var path = TradeController.PATH + "/" + trade + "/" + request.command();
        return execute(key, trade, path, request, end, result ->
                trade.equals(result.tradeId()) && "CANCELLED".equals(result.status())
                && result.version() == request.expectedTradeVersion() + 1 && result.endedAt() != null
                && code.equals(result.endReason()) && result.withoutReports());
    }

    Result complete(UUID actor, UUID trade, String requestKey, long version, boolean buyer, Supplier<Decision> report) {
        var key = new Key(actor, "complete", requestKey);
        var path = TradeController.PATH + "/" + trade + "/confirm-completion";
        return execute(key, trade, path, version, report, result ->
                trade.equals(result.tradeId()) && result.version() == version + 1 && result.matchesReport(buyer));
    }

    private Result execute(Key key, UUID target, String path, Object request, Supplier<Decision> select,
                           Predicate<Result> matches) {
        var hash = CommandClaims.digest(json, List.of("POST", path, key.userId(), request));
        var grant = transaction.execute(tx -> claims.acquire(key, hash));
        if (grant.completed() != null) return replay(grant.completed(), target, matches).afterCommit();

        Decision decision;
        try {
            decision = transaction.execute(tx -> {
                claims.verify(key, hash, grant.token());
                var outcome = select.get();
                var resource = outcome.accepted() == null ? target : outcome.accepted().tradeId();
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

    private Decision replay(Receipt row, UUID target, Predicate<Result> matches) {
        if (row.responseBody() == null || row.resourceId() == null) {
            throw new DataRetrievalFailureException("Incomplete reservation receipt.");
        }
        try {
            var body = json.readTree(row.responseBody());
            if (row.responseCode() == 201 || row.responseCode() == 200) {
                var result = json.treeToValue(body, Result.class);
                var outcome = new Decision(result, null);
                if (result != null && result.reservationDueAt() != null && row.resourceId().equals(result.tradeId())
                        && outcome.code() == row.responseCode() && body.equals(json.readTree(json.writeValueAsString(result)))
                        && matches.test(result)) return outcome;
            } else if (target.equals(row.resourceId()) && body.size() == 1) {
                var outcome = Decision.reject(Rejection.valueOf(body.path("code").asText()));
                if (outcome.code() == row.responseCode()) return outcome;
            }
        } catch (JsonProcessingException | IllegalArgumentException failure) {
            throw new DataRetrievalFailureException("Invalid reservation receipt.", failure);
        }
        throw new DataRetrievalFailureException("Inconsistent reservation receipt.");
    }
}
