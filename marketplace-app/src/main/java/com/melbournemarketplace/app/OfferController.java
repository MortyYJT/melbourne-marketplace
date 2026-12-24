package com.melbournemarketplace.app;

import com.fasterxml.jackson.databind.JsonNode;
import com.melbournemarketplace.user.UserAccounts;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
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

    OfferController(OfferResponses responses, UserAccounts accounts) {
        this.responses = responses;
        this.accounts = accounts;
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
