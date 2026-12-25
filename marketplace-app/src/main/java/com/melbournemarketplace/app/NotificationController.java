package com.melbournemarketplace.app;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.melbournemarketplace.notification.RecipientNotifications;
import com.melbournemarketplace.notification.RecipientNotifications.Position;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

@RestController
class NotificationController {
    static final String PATH = "/api/v1/notifications";
    private final RecipientNotifications history;
    private final ListingCursors cursors;

    NotificationController(RecipientNotifications history, ListingCursors cursors) {
        this.history = history;
        this.cursors = cursors;
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    record Page(List<NotificationView> items, String nextCursor) {}

    @GetMapping(PATH)
    Page page(@AuthenticationPrincipal Jwt access, HttpServletRequest request, HttpServletResponse response) {
        response.setHeader("Cache-Control", "no-store");
        var recipient = UUID.fromString(access.getSubject());
        int limit = CommandHttp.pageLimit(request, Set.of("cursor", "limit", "unread"));
        Boolean unread = switch (request.getParameter("unread")) {
            case null -> null;
            case "true" -> true;
            case "false" -> false;
            default -> throw DraftRequest.malformed();
        };
        String scope = "notifications-v1|" + recipient + "|" + unread;
        var cursor = request.getParameter("cursor");
        Position after = null;
        if (cursor != null) {
            var parts = cursors.verify(scope, cursor).split("/");
            after = new Position(Instant.parse(parts[0]), UUID.fromString(parts[1]));
        }
        var rows = history.page(recipient, unread, after, limit + 1);
        var items = rows.stream().limit(limit).map(NotificationView::of).toList();
        if (rows.size() <= limit) return new Page(items, null);
        var last = items.getLast();
        return new Page(items, cursors.sign(scope, last.createdAt() + "/" + last.notificationId()));
    }

    @PutMapping(PATH + "/{id}/read")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void markRead(@AuthenticationPrincipal Jwt access, @PathVariable String id,
                  HttpServletRequest request, HttpServletResponse response) {
        response.setHeader("Cache-Control", "no-store");
        if (!request.getParameterMap().isEmpty()) throw DraftRequest.malformed();
        if (!history.markRead(UUID.fromString(access.getSubject()), DraftRequest.uuid(id))) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        }
    }
}
