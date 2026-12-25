package com.melbournemarketplace.app;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.melbournemarketplace.common.EventEnvelope;
import com.melbournemarketplace.common.EventEnvelope.Fact;
import com.melbournemarketplace.common.Ids;
import com.melbournemarketplace.common.Inbox;
import com.melbournemarketplace.notification.BusinessNotifications;
import com.melbournemarketplace.notification.BusinessNotifications.Notice;
import java.time.Duration;
import java.time.temporal.ChronoUnit;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Service
public class ImmediateNotifications {
    public enum Result { APPLIED, DUPLICATE, IGNORED, INVALID, UNMATCHED }

    private final ObjectMapper json;
    private final NotificationRecipients recipients;
    private final Inbox inbox;
    private final BusinessNotifications notifications;
    private final long windowMicros;

    ImmediateNotifications(ObjectMapper json, NotificationRecipients recipients, Inbox inbox,
                           BusinessNotifications notifications,
                           @Value("${marketplace.email.batch-window:120s}") Duration window) {
        if (!window.isPositive() || window.getNano() % 1_000 != 0) {
            throw new IllegalArgumentException("Use a positive email batch window in whole microseconds.");
        }
        this.windowMicros = window.dividedBy(ChronoUnit.MICROS.getDuration());
        this.json = json;
        this.recipients = recipients;
        this.inbox = inbox;
        this.notifications = notifications;
    }

    /** Both delivery paths pass the original envelope. Storage errors propagate so callers can retry. */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public Result deliver(String key, byte[] body) {
        return deliver(key, null, body);
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public Result deliver(String key, String tag, byte[] body) {
        Fact fact;
        try {
            fact = EventEnvelope.fact(json, key, body);
        } catch (EventEnvelope.Invalid invalid) {
            return tag == null ? Result.UNMATCHED : Result.INVALID;
        }
        if (tag != null && !tag.equals(fact.eventType())) return Result.INVALID;
        inbox.limitLockWait();
        if (!recipients.consistent(fact)) return Result.UNMATCHED;
        if ("ListingOfflined".equals(tag)) {
            var reason = fact.payload().get("reason").asText();
            if (reason.equals("SELLER") || reason.equals("COMPLETION_TIMEOUT")) return Result.IGNORED;
        }
        var delivery = recipients.resolve(fact);
        if (delivery == null) return Result.UNMATCHED;
        if (inbox.record("immediate-v1", fact.eventId()) == 0) return Result.DUPLICATE;

        var result = Result.DUPLICATE;
        for (var user : delivery.users().stream().sorted().toList()) {
            var notice = new Notice(Ids.newId(), user, fact.eventId(), fact.aggregateType(), fact.aggregateId(),
                    delivery.node(), delivery.actionId());
            if (notifications.record(notice, notice.businessKey(), delivery.listing(), windowMicros) == 0) continue;
            if (delivery.node().email) notifications.queueEmail(Ids.newId(), notice.id());
            result = Result.APPLIED;
        }
        return result;
    }
}
