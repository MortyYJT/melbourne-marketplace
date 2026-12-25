package com.melbournemarketplace.notification;

import com.melbournemarketplace.notification.EmailDeliveries.Member;
import com.melbournemarketplace.notification.EmailDeliveries.State;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

/** Validate the stored group before trusting the first row as its shared state. */
public record FrozenEmail(String key, String type, State state) {
    private static final Set<String> REMINDERS = Set.of(
            "RESERVATION_LAST_2H", "RESERVED_DAY_7", "COMPLETION_LAST_24H", "LISTING_LAST_3D");
    private static final Pattern ID = Pattern.compile("[0-9a-f]{8}-(?:[0-9a-f]{4}-){3}[0-9a-f]{12}");

    public boolean reminder() {
        return REMINDERS.contains(type);
    }

    public static FrozenEmail from(String key, List<Member> rows) {
        var first = rows.getFirst();
        var group = new FrozenEmail(key, first.type(), first.state());
        if (!group.validState()) return null;
        if (rows.size() == 1) {
            if (!first.notice().toString().equals(key)) return null;
            if (group.reminder()) return group;
            for (var node : BusinessNotifications.Node.values()) {
                if (node.email && node.name().equals(first.type())) return group;
            }
            return null;
        }
        if (!key.startsWith("batch:") || !ID.matcher(key.substring(6)).matches()) return null;
        if (!first.type().equals("N01") && !first.type().equals("N02")) return null;
        if (first.listing() == null || !ID.matcher(first.listing()).matches()) return null;
        long width;
        try {
            width = Long.parseLong(first.width());
        } catch (NumberFormatException invalid) {
            return null;
        }
        if (width <= 0) return null;
        // After a refusal the retry date no longer identifies the original UTC window.
        long window = Math.floorDiv(first.createdMicros(), width);
        for (var row : rows) {
            if (!first.recipient().equals(row.recipient()) || !first.type().equals(row.type())
                    || !first.listing().equals(row.listing()) || !first.width().equals(row.width())
                    || window != Math.floorDiv(row.createdMicros(), width)
                    || !group.state.equals(row.state())) return null;
        }
        return group;
    }

    private boolean validState() {
        if (state.attempts() > 4) return false;
        if ("SENT".equals(state.status())) return state.reference() != null && ID.matcher(state.reference()).matches();
        if (state.reference() != null) return false;
        return switch (state.status()) {
            case "PENDING" -> state.due() != null && state.attempts() < 4
                    && (state.reason() == null || "TRANSIENT_REFUSAL".equals(state.reason()));
            case "SENDING" -> state.due() == null && (("CLAIMED".equals(state.reason()) && state.attempts() < 4)
                    || ("HANDOFF".equals(state.reason()) && state.attempts() > 0));
            case "UNKNOWN" -> state.attempts() > 0 && state.reason() != null
                    && Set.of("UNCONFIRMED", "LOOKUP_ONCE", "LOOKUP_TWICE", "LOOKUP_EXHAUSTED").contains(state.reason());
            case "FAILED", "SKIPPED" -> true;
            default -> false;
        };
    }
}
