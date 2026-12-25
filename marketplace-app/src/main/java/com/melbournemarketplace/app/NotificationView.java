package com.melbournemarketplace.app;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.melbournemarketplace.notification.RecipientNotifications.Notice;
import java.time.Instant;
import java.util.UUID;

@JsonInclude(JsonInclude.Include.NON_NULL)
record NotificationView(UUID notificationId, String type, UUID subjectId, String summary, Instant createdAt, Instant readAt) {
    static NotificationView of(Notice row) {
        return new NotificationView(row.id(), row.type(), row.subjectId(), summary(row.type()), row.createdAt(), row.readAt());
    }

    // A historical reminder conveys no current deadline or permission to act.
    private static String summary(String type) {
        return switch (type) {
            case "N01" -> "You received an offer on your listing.";
            case "N02" -> "You received a counteroffer.";
            case "N03" -> "The other party updated their offer.";
            case "N04" -> "The buyer agreed to your counteroffer.";
            case "N05" -> "The other party rejected your offer.";
            case "N06" -> "The buyer withdrew their offer.";
            case "N07" -> "The offer expired.";
            case "N08" -> "The seller accepted your offer.";
            case "RESERVATION_LAST_2H" -> "The deadline to confirm your reservation was approaching.";
            case "N10" -> "The buyer confirmed the reservation.";
            case "N11" -> "The buyer declined the reservation.";
            case "N12" -> "The reservation expired without confirmation.";
            case "N13" -> "The other party cancelled the trade.";
            case "RESERVED_DAY_3" -> "Neither party had reported completion at the day 3 reminder.";
            case "RESERVED_DAY_7" -> "Neither party had reported completion at the day 7 reminder.";
            case "N16" -> "The other party reported that the trade was complete.";
            case "COMPLETION_LAST_24H" -> "The deadline to confirm trade completion was approaching.";
            case "N18" -> "Both parties confirmed that the trade was complete.";
            case "N19" -> "The trade closed without both parties confirming completion.";
            case "LISTING_LAST_3D" -> "Your listing was nearing its expiry date.";
            case "N21" -> "Your listing expired and was taken offline.";
            case "N22" -> "Your offer closed when the listing went offline.";
            case "N23" -> "Your offer closed because the item was sold.";
            case "N24" -> "Your account was flagged for frequent cancellations.";
            case "N25" -> "The frequent cancellation flag was removed from your account.";
            default -> "You received a marketplace update.";
        };
    }
}
