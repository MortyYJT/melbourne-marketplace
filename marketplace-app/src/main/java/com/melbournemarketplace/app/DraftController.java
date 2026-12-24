package com.melbournemarketplace.app;

import com.fasterxml.jackson.databind.JsonNode;
import com.melbournemarketplace.user.UserAccounts;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

@RestController
class DraftController {
    static final String PATH = "/api/v1/listings";
    private final DraftCommands commands;
    private final UserAccounts accounts;

    DraftController(DraftCommands commands, UserAccounts accounts) {
        this.commands = commands;
        this.accounts = accounts;
    }

    @PostMapping(PATH)
    @ResponseStatus(HttpStatus.CREATED)
    DraftCommands.Result create(@AuthenticationPrincipal Jwt access, HttpServletRequest request,
                                @RequestBody JsonNode body) {
        return commands.create(seller(access), CommandHttp.requestKey(request), DraftRequest.parse(body));
    }

    @PatchMapping(PATH + "/{id}")
    DraftCommands.Result edit(@AuthenticationPrincipal Jwt access, @PathVariable String id,
                              HttpServletRequest request, HttpServletResponse response, @RequestBody JsonNode body) {
        return commands.edit(seller(access), CommandHttp.requestKey(request), DraftRequest.uuid(id), DraftRequest.patch(body),
                response.getHeader(CorrelationIdFilter.HEADER));
    }

    private UUID seller(Jwt access) {
        var seller = UUID.fromString(access.getSubject());
        if (accounts.account(seller).isEmpty()) throw new ResponseStatusException(HttpStatus.UNAUTHORIZED);
        return seller;
    }
}
