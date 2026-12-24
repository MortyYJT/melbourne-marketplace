package com.melbournemarketplace.app;

import com.fasterxml.jackson.databind.JsonNode;
import com.melbournemarketplace.listing.Suburbs;
import com.melbournemarketplace.user.UserAccounts;
import java.util.Set;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/api/v1/users/me")
class ProfileController {
    private static final Set<String> FIELDS = Set.of("displayName", "defaultSuburbId");
    private final UserAccounts users;
    private final Suburbs suburbs;

    ProfileController(UserAccounts users, Suburbs suburbs) {
        this.users = users;
        this.suburbs = suburbs;
    }

    @PatchMapping
    @Transactional
    public Account update(@AuthenticationPrincipal Jwt access, @RequestBody JsonNode body) {
        if (!body.isObject() || body.properties().stream()
                .anyMatch(field -> !FIELDS.contains(field.getKey()) || !field.getValue().isTextual())) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        }
        String name = body.path("displayName").textValue();
        if (name != null && (name.isBlank() || name.indexOf(0) >= 0)) {
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY);
        }
        UUID suburb = null;
        if (body.has("defaultSuburbId")) {
            var text = body.get("defaultSuburbId").textValue();
            if (!text.matches("[0-9a-fA-F]{8}(-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}")) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
            }
            suburb = UUID.fromString(text);
            if (!suburbs.exists(suburb)) throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY);
        }
        var owner = UUID.fromString(access.getSubject());
        if (!body.isEmpty()) users.updateProfile(owner, name == null ? null : name.strip(), suburb);
        return Account.from(users.account(owner));
    }
}
