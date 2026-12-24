package com.melbournemarketplace.app;

import com.fasterxml.jackson.databind.JsonNode;
import com.melbournemarketplace.user.UserAccounts;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

@RestController
class ListingController {
    static final String PATH = "/api/v1/listings";
    static final String DETAIL = PATH + "/{id:[0-9a-fA-F-]{36}}";
    private final ListingDetails details;
    private final ListingCommands commands;
    private final UserAccounts accounts;

    ListingController(ListingCommands commands, UserAccounts accounts, ListingDetails details) {
        this.details = details;
        this.commands = commands;
        this.accounts = accounts;
    }

    @GetMapping(DETAIL)
    JsonNode detail(@AuthenticationPrincipal Jwt access, @PathVariable String id, HttpServletResponse response) {
        response.setHeader("Cache-Control", "no-store");
        var viewer = access == null ? null : UUID.fromString(access.getSubject());
        return details.read(DraftRequest.uuid(id), viewer);
    }

    @PostMapping(PATH)
    @ResponseStatus(HttpStatus.CREATED)
    ListingCommands.Result create(@AuthenticationPrincipal Jwt access, HttpServletRequest request,
                                @RequestBody JsonNode body) {
        return commands.create(seller(access), CommandHttp.requestKey(request), DraftRequest.parse(body));
    }

    @PatchMapping(PATH + "/{id}")
    ListingCommands.Result edit(@AuthenticationPrincipal Jwt access, @PathVariable String id,
                              HttpServletRequest request, HttpServletResponse response, @RequestBody JsonNode body) {
        return commands.edit(seller(access), CommandHttp.requestKey(request), DraftRequest.uuid(id), DraftRequest.patch(body),
                response.getHeader(CorrelationIdFilter.HEADER));
    }

    @PostMapping(PATH + "/{id}/{action:publish|renew|unpublish|mark-sold}")
    ListingCommands.Result transition(@AuthenticationPrincipal Jwt access, @PathVariable String id,
                                       @PathVariable String action, HttpServletRequest request,
                                       HttpServletResponse response, @RequestBody JsonNode body) {
        var target = new ListingCommands.Target(DraftRequest.uuid(id), DraftRequest.expectedReadVersion(body),
                response.getHeader(CorrelationIdFilter.HEADER));
        return commands.transition(seller(access), CommandHttp.requestKey(request), action, target);
    }

    private UUID seller(Jwt access) {
        var seller = UUID.fromString(access.getSubject());
        if (accounts.account(seller).isEmpty()) throw new ResponseStatusException(HttpStatus.UNAUTHORIZED);
        return seller;
    }
}
