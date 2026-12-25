package com.melbournemarketplace.app;

import com.fasterxml.jackson.databind.JsonNode;
import com.melbournemarketplace.user.UserContacts;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.util.List;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@RestController
class TradeController {
    static final String PATH = "/api/v1/trades";
    private final ReservationConfirmation confirmation;
    private final TradeContacts contacts;
    private final ReservationEnd ending;
    private final TradeCompletion completion;
    private final TradeViews views;

    TradeController(ReservationConfirmation confirmation, TradeContacts contacts, ReservationEnd ending,
                    TradeCompletion completion, TradeViews views) {
        this.confirmation = confirmation;
        this.contacts = contacts;
        this.ending = ending;
        this.completion = completion;
        this.views = views;
    }

    @GetMapping(PATH + "/mine")
    TradeViews.Page mine(@AuthenticationPrincipal Jwt access, HttpServletRequest request, HttpServletResponse response) {
        response.setHeader("Cache-Control", "no-store");
        return views.page(UUID.fromString(access.getSubject()), CommandHttp.pageLimit(request), request.getParameter("cursor"));
    }

    @GetMapping(PATH + "/{id}")
    TradeView detail(@AuthenticationPrincipal Jwt access, @PathVariable String id,
                     HttpServletRequest request, HttpServletResponse response) {
        response.setHeader("Cache-Control", "no-store");
        if (!request.getParameterMap().isEmpty()) throw DraftRequest.malformed();
        return views.detail(UUID.fromString(access.getSubject()), DraftRequest.uuid(id));
    }

    @GetMapping(PATH + "/{id}/contacts")
    List<UserContacts.Contact> contacts(@AuthenticationPrincipal Jwt access, @PathVariable String id,
                                        HttpServletRequest request, HttpServletResponse response) {
        response.setHeader("Cache-Control", "no-store");
        if (!request.getParameterMap().isEmpty()) throw DraftRequest.malformed();
        return contacts.read(UUID.fromString(access.getSubject()), DraftRequest.uuid(id));
    }

    @PutMapping(PATH + "/{id}/contacts")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void replace(@AuthenticationPrincipal Jwt access, @PathVariable String id, @RequestBody JsonNode body,
                 HttpServletRequest request, HttpServletResponse response) {
        response.setHeader("Cache-Control", "no-store");
        if (!request.getParameterMap().isEmpty()) throw DraftRequest.malformed();
        contacts.replace(UUID.fromString(access.getSubject()), DraftRequest.uuid(id), TradeChannels.parse(body));
    }

    @PostMapping(PATH + "/{id}/confirm-reservation")
    ReservationReceipts.Result confirm(@AuthenticationPrincipal Jwt access, @PathVariable String id,
                                       @RequestBody JsonNode body, HttpServletRequest request,
                                       HttpServletResponse response) {
        if (!request.getParameterMap().isEmpty()) throw DraftRequest.malformed();
        return confirmation.confirm(UUID.fromString(access.getSubject()), DraftRequest.uuid(id),
                CommandHttp.requestKey(request), TradeChannels.parse(body),
                response.getHeader(CorrelationIdFilter.HEADER));
    }

    @PostMapping(PATH + "/{id}/confirm-completion")
    ReservationReceipts.Result complete(@AuthenticationPrincipal Jwt access, @PathVariable String id,
                                        @RequestBody JsonNode body, HttpServletRequest request,
                                        HttpServletResponse response) {
        if (!request.getParameterMap().isEmpty() || !body.isObject() || body.size() != 1) throw DraftRequest.malformed();
        return completion.report(UUID.fromString(access.getSubject()), DraftRequest.uuid(id),
                CommandHttp.requestKey(request), DraftRequest.version(body.get("expectedTradeVersion")),
                response.getHeader(CorrelationIdFilter.HEADER));
    }

    @PostMapping(PATH + "/{id}/{command:decline|cancel}")
    ReservationReceipts.Result end(@AuthenticationPrincipal Jwt access, @PathVariable String id,
                                   @PathVariable String command, @RequestBody JsonNode body,
                                   HttpServletRequest request, HttpServletResponse response) {
        if (!request.getParameterMap().isEmpty()) throw DraftRequest.malformed();
        return ending.end(UUID.fromString(access.getSubject()), DraftRequest.uuid(id),
                CommandHttp.requestKey(request), ReservationEndRequest.parse(command, body),
                response.getHeader(CorrelationIdFilter.HEADER));
    }
}
