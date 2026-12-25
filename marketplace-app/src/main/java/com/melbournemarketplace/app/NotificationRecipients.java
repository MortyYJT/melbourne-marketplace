package com.melbournemarketplace.app;

import com.melbournemarketplace.common.EventEnvelope.Fact;
import com.melbournemarketplace.common.NotificationSources;
import com.melbournemarketplace.common.NotificationSources.Clock;
import com.melbournemarketplace.listing.OfflineHistory;
import com.melbournemarketplace.notification.BusinessNotifications.Node;
import com.melbournemarketplace.trade.NotificationHistory;
import com.melbournemarketplace.trade.NotificationHistory.Offer;
import com.melbournemarketplace.trade.NotificationHistory.Transition;
import com.melbournemarketplace.user.RiskHistory;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;
import org.springframework.stereotype.Component;

@Component
final class NotificationRecipients {
    record Delivery(Node node, String actionId, List<UUID> users, UUID listing) {
        Delivery(Node node, String actionId, List<UUID> users) {
            this(node, actionId, users, null);
        }
    }

    private final NotificationHistory history;
    private final OfflineHistory listings;
    private final NotificationSources sources;
    private final RiskHistory risks;

    NotificationRecipients(NotificationHistory history, OfflineHistory listings,
                           NotificationSources sources, RiskHistory risks) {
        this.history = history;
        this.listings = listings;
        this.sources = sources;
        this.risks = risks;
    }

    boolean consistent(Fact fact) {
        return sources.consistent(fact, fact.payload().toString());
    }

    // No match means no Inbox entry. A later delivery of the correct fact must remain possible.
    Delivery resolve(Fact fact) {
        return switch (fact.eventType()) {
            case "OfferSubmitted", "OfferRoundAdded", "OfferEnded" -> offer(fact);
            case "ReservationCreated", "ReservationConfirmed", "ReservationEnded",
                 "CompletionReported", "TradeCompleted", "CompletionClosed" -> trade(fact);
            case "ListingOfflined" -> expiry(fact);
            case "RiskFlagStarted", "RiskFlagEnded" -> risk(fact);
            default -> null;
        };
    }

    private Delivery offer(Fact fact) {
        var p = fact.payload();
        var round = p.get("round").longValue();
        var offer = history.offer(fact.aggregateId(), round);
        if (offer == null) return null;
        var recipient = fact.reference("recipientId");
        if (!recipient.equals(offer.buyer()) && !recipient.equals(offer.seller())) return null;
        var action = p.get("action").textValue();
        Node node;
        if (fact.eventType().equals("OfferEnded")) {
            if (offer.currentRound() != round || offer.version() != fact.aggregateVersion()
                    || !offer.status().equals(action) || !offer.updatedAt().equals(fact.occurredAt())) return null;
            node = ended(offer, recipient, p.path("reason").asText());
        } else {
            if (round != fact.aggregateVersion() || !offer.action().equals(action) || p.has("reason")
                    || !offer.occurredAt().equals(fact.occurredAt()) || offer.actor().equals(recipient)
                    || (round == 1) != fact.eventType().equals("OfferSubmitted")) return null;
            node = switch (action) {
                case "SUBMIT" -> recipient.equals(offer.seller()) ? Node.N01 : null;
                case "COUNTER" -> Node.N02;
                case "UPDATE" -> Node.N03;
                case "AGREE" -> recipient.equals(offer.seller()) ? Node.N04 : null;
                default -> null;
            };
        }
        return node == null ? null : new Delivery(node, Long.toString(round), List.of(recipient), offer.listing());
    }

    private Node ended(Offer offer, UUID recipient, String reason) {
        return switch (offer.status()) {
            case "REJECTED" -> reason.equals("OFFER_REJECTED") && recipient.equals(offer.actor()) ? Node.N05 : null;
            case "WITHDRAWN" -> reason.equals("OFFER_WITHDRAWN") && recipient.equals(offer.seller()) ? Node.N06 : null;
            // The writer already emitted one expiry fact for each participant.
            case "EXPIRED" -> reason.equals("OFFER_EXPIRED") && !offer.updatedAt().isBefore(offer.expiresAt())
                    ? Node.N07 : null;
            case "CLOSED" -> recipient.equals(offer.buyer()) && offer.updatedAt().isBefore(offer.expiresAt())
                    ? closed(offer, reason) : null;
            default -> null;
        };
    }

    private Node closed(Offer offer, String reason) {
        var at = offer.updatedAt();
        var end = history.lastEnd(offer.listing(), at);
        if (end != null && end.endedAt().equals(at)) {
            return switch (end.status()) {
                case "COMPLETED" -> reason.equals("LISTING_SOLD") ? Node.N23 : null;
                case "CLOSED" -> reason.equals("COMPLETION_TIMEOUT") ? Node.N22 : null;
                default -> null;
            };
        }
        var offline = listings.currentReason(offer.listing(), at);
        if (offline == null) {
            var clock = listingClock(offer.listing(), at, end);
            if (clock == null) return null;
            offline = at.isBefore(clock.expiresAt()) ? "SELLER" : "EXPIRED";
        }
        return switch (reason) {
            case "LISTING_EXPIRED" -> offline.equals("EXPIRED") ? Node.N22 : null;
            case "LISTING_UNPUBLISHED" -> offline.equals("SELLER") ? Node.N22 : null;
            default -> null;
        };
    }

    private Delivery trade(Fact fact) {
        var t = history.transition(fact.aggregateId(), fact.aggregateVersion(), fact.occurredAt());
        if (t == null) return null;
        var p = fact.payload();
        if (p.has("listingId")) {
            if (!t.listing().equals(fact.reference("listingId")) || !t.status().equals(p.get("status").asText())
                    || (p.has("reason") && !fact.eventType().equals("ReservationEnded"))) return null;
        } else {
            if (!t.role().equals(p.get("actorRole").asText())) return null;
            if (fact.eventType().equals("CompletionReported")) {
                if (!p.has("completionDueAt") || !OffsetDateTime.parse(p.get("completionDueAt").asText())
                        .toInstant().equals(t.completionDueAt())) return null;
            } else if (p.has("completionDueAt")) return null;
        }
        var other = t.role().equals("BUYER") ? t.seller() : t.buyer();
        var version = Long.toString(fact.aggregateVersion());
        return switch (fact.eventType()) {
            case "ReservationCreated" -> t.action().equals("ACCEPT") && t.role().equals("SELLER")
                    ? new Delivery(Node.N08, version, List.of(t.buyer())) : null;
            case "ReservationConfirmed" -> t.action().equals("CONFIRM_RESERVATION") && t.role().equals("BUYER")
                    ? new Delivery(Node.N10, version, List.of(t.buyer(), t.seller())) : null;
            case "ReservationEnded" -> reservationEnd(t, version, p.path("reason").asText(), other);
            case "CompletionReported" -> confirmed(t, "PENDING_COMPLETION")
                    ? new Delivery(Node.N16, version, List.of(other)) : null;
            case "TradeCompleted" -> confirmed(t, "COMPLETED")
                    ? new Delivery(Node.N18, version, List.of(t.buyer(), t.seller())) : null;
            case "CompletionClosed" -> t.status().equals("CLOSED") && t.action().equals("CLOSE")
                    && t.role().equals("SYSTEM") && "COMPLETION_TIMEOUT".equals(t.endReason())
                    ? new Delivery(Node.N19, version, List.of(t.buyer(), t.seller())) : null;
            default -> null;
        };
    }

    private boolean confirmed(Transition t, String status) {
        return t.status().equals(status) && t.action().equals("CONFIRM_COMPLETION") && !t.role().equals("SYSTEM");
    }

    private Delivery reservationEnd(Transition t, String version, String reason, UUID other) {
        if (!reason.equals(t.endReason())) return null;
        if (t.status().equals("EXPIRED")) {
            return reason.equals("RESERVATION_TIMEOUT") && t.action().equals("EXPIRE") && t.role().equals("SYSTEM")
                    ? new Delivery(Node.N12, version, List.of(t.buyer(), t.seller())) : null;
        }
        if (reason.equals("BUYER_DECLINED") && t.action().equals("DECLINE") && t.role().equals("BUYER")
                && t.fromStatus().equals("PENDING_CONFIRMATION")) {
            return new Delivery(Node.N11, version, List.of(t.seller()));
        }
        boolean committed = t.role().equals("SELLER") || (t.role().equals("BUYER") && t.fromStatus().equals("RESERVED"));
        return committed && t.action().equals("CANCEL") && reason.equals(t.role() + "_CANCELLED")
                ? new Delivery(Node.N13, version, List.of(other)) : null;
    }

    private Delivery expiry(Fact fact) {
        var p = fact.payload();
        if (!p.get("reason").asText().equals("EXPIRED")) return null;
        var generation = p.get("expiryGeneration").longValue();
        var seller = listings.expiredSeller(fact.aggregateId(), p.get("contentVersion").longValue(),
                fact.aggregateVersion(), generation, fact.occurredAt());
        if (seller == null) return null;
        var end = history.lastEnd(fact.aggregateId(), fact.occurredAt());
        if (end != null && end.endedAt().equals(fact.occurredAt())) return null;
        var clock = listingClock(fact.aggregateId(), fact.occurredAt(), end);
        if (clock == null || clock.generation() != generation || clock.expiresAt().isAfter(fact.occurredAt())) return null;
        return new Delivery(Node.N21, Long.toString(generation), List.of(seller));
    }

    private Clock listingClock(UUID listing, Instant at, NotificationHistory.End end) {
        var clock = sources.listingClock(listing, at);
        if (clock == null || end == null || clock.createdAt().isAfter(end.endedAt())) return clock;
        // A release inside the lead window creates no reminder. Restore the elapsed pauses from history.
        var paused = history.pauses(listing, clock.createdAt(), at);
        return new Clock(clock.generation() + paused.generations(), clock.createdAt(),
                clock.expiresAt().plus(paused.micros(), ChronoUnit.MICROS));
    }

    private Delivery risk(Fact fact) {
        var period = fact.reference("periodId");
        var started = fact.eventType().equals("RiskFlagStarted");
        if (!risks.matches(fact.aggregateId(), period, started, fact.aggregateVersion(), fact.occurredAt())) return null;
        return new Delivery(started ? Node.N24 : Node.N25, period.toString(), List.of(fact.aggregateId()));
    }
}
