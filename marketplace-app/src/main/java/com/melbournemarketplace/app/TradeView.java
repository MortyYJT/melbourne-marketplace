package com.melbournemarketplace.app;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.melbournemarketplace.trade.TradeHistory.Trade;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

@JsonInclude(JsonInclude.Include.NON_NULL)
record TradeView(UUID tradeId, String status, long version, Instant reservationDueAt, Instant reservedAt,
                 Instant completionDueAt, Instant buyerConfirmedAt, Instant sellerConfirmedAt, Instant completedAt,
                 Instant endedAt, String endReason, UUID offerId, int acceptedRound, UUID listingId,
                 long listingVersion, long amountCents, String role, List<String> selectedChannels,
                 List<String> allowedActions, List<Step> history, ObjectNode listingAtAcceptance) {
    record Step(String status, Instant at) {}

    static TradeView of(UUID viewer, Trade trade, List<Step> history, List<String> grants,
                        boolean active, ObjectNode listing) {
        boolean buyer = viewer.equals(trade.buyerId());
        boolean committed = !buyer || trade.reservedAt() != null;
        return new TradeView(trade.id(), trade.status(), trade.version(), trade.reservationDueAt(),
                trade.reservedAt(), trade.completionDueAt(), trade.buyerConfirmedAt(), trade.sellerConfirmedAt(),
                trade.completedAt(), trade.endedAt(), trade.endReason(), trade.offerId(), trade.acceptedRound(),
                trade.listingId(), trade.listingVersionNo(), trade.amountCents(), buyer ? "BUYER" : "SELLER",
                active && committed ? grants : null, active ? actions(trade, buyer) : List.of(), history, listing);
    }

    private static List<String> actions(Trade trade, boolean buyer) {
        return switch (trade.status()) {
            case "PENDING_CONFIRMATION" -> buyer ? List.of("confirmReservation", "decline")
                    : List.of("cancel", "replaceGrants");
            case "RESERVED" -> List.of("complete", "cancel", "replaceGrants");
            case "PENDING_COMPLETION" -> (buyer ? trade.buyerConfirmedAt() : trade.sellerConfirmedAt()) == null
                    ? List.of("complete", "replaceGrants") : List.of("replaceGrants");
            default -> List.of();
        };
    }
}
