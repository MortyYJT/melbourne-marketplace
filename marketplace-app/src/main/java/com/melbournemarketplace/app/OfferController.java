package com.melbournemarketplace.app;

import com.fasterxml.jackson.databind.JsonNode;
import com.melbournemarketplace.user.UserAccounts;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.util.Set;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

@RestController
class OfferController {
    static final String PATH = "/api/v1/offers";
    private final OfferResponses responses;
    private final UserAccounts accounts;
    private final OfferViews views;
    private final Acceptance acceptance;

    OfferController(OfferResponses responses, UserAccounts accounts, OfferViews views, Acceptance acceptance) {
        this.responses = responses;
        this.accounts = accounts;
        this.views = views;
        this.acceptance = acceptance;
    }

    @GetMapping({PATH + "/mine", ListingController.PATH + "/{id}/offers"})
    OfferViews.Page page(@AuthenticationPrincipal Jwt access, @PathVariable(required = false) String id,
                         HttpServletRequest request, HttpServletResponse response) {
        response.setHeader("Cache-Control", "no-store");
        var parameters = request.getParameterMap();
        if (!Set.of("limit", "cursor").containsAll(parameters.keySet())
                || parameters.values().stream().anyMatch(values -> values.length != 1)) throw DraftRequest.malformed();
        var size = request.getParameter("limit");
        if (size != null && !size.matches("[1-9][0-9]?|100")) throw DraftRequest.malformed();
        return views.page(UUID.fromString(access.getSubject()), id == null ? null : DraftRequest.uuid(id),
                size == null ? 20 : Integer.parseInt(size), request.getParameter("cursor"));
    }

    @GetMapping(PATH + "/{id}")
    OfferView detail(@AuthenticationPrincipal Jwt access, @PathVariable String id,
                     HttpServletRequest request, HttpServletResponse response) {
        response.setHeader("Cache-Control", "no-store");
        if (!request.getParameterMap().isEmpty()) throw DraftRequest.malformed();
        return views.detail(UUID.fromString(access.getSubject()), DraftRequest.uuid(id));
    }

    @PostMapping(PATH + "/{id}/accept")
    ResponseEntity<ReservationReceipts.Result> accept(@AuthenticationPrincipal Jwt access, @PathVariable String id,
                                                    @RequestBody JsonNode body, HttpServletRequest request,
                                                    HttpServletResponse response) {
        var result = acceptance.accept(UUID.fromString(access.getSubject()), DraftRequest.uuid(id),
                CommandHttp.requestKey(request), AcceptanceRequest.parse(body),
                response.getHeader(CorrelationIdFilter.HEADER));
        return ResponseEntity.status(HttpStatus.CREATED).body(result);
    }

    @PostMapping(PATH + "/{id}/{command:rounds|withdraw|reject}")
    ResponseEntity<OfferReceipts.Result> respond(@AuthenticationPrincipal Jwt access, @PathVariable String id,
                                                @PathVariable String command, @RequestBody JsonNode body,
                                                HttpServletRequest request, HttpServletResponse response) {
        var actor = UUID.fromString(access.getSubject());
        if (accounts.account(actor).isEmpty()) throw new ResponseStatusException(HttpStatus.UNAUTHORIZED);
        var result = responses.respond(actor, CommandHttp.requestKey(request), DraftRequest.uuid(id), command,
                OfferAction.parse(command, body), response.getHeader(CorrelationIdFilter.HEADER));
        return ResponseEntity.status(result.responseCode()).body(result);
    }
}
