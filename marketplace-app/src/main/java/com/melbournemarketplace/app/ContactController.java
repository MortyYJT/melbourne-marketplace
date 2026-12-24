package com.melbournemarketplace.app;

import com.fasterxml.jackson.databind.JsonNode;
import com.melbournemarketplace.trade.ContactCommitments;
import com.melbournemarketplace.user.UserAccounts;
import com.melbournemarketplace.user.UserContacts;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/api/v1/users/me/contacts")
class ContactController {
    private static final Set<String> CHANNELS = Set.of("WECHAT", "PHONE", "WHATSAPP", "EMAIL");
    private final UserAccounts users;
    private final UserContacts contacts;
    private final ContactCommitments commitments;

    ContactController(UserAccounts users, UserContacts contacts, ContactCommitments commitments) {
        this.users = users;
        this.contacts = contacts;
        this.commitments = commitments;
    }

    @GetMapping
    List<UserContacts.Contact> list(@AuthenticationPrincipal Jwt access) {
        var owner = UUID.fromString(access.getSubject());
        if (users.account(owner).isEmpty()) throw new ResponseStatusException(HttpStatus.UNAUTHORIZED);
        return contacts.list(owner);
    }

    @PutMapping("/{channel}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @Transactional
    public void put(@AuthenticationPrincipal Jwt access, @PathVariable String channel, @RequestBody JsonNode body) {
        if (!body.isObject() || body.size() != 1 || !body.path("value").isTextual()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        }
        var value = body.get("value").textValue().strip();
        if (value.indexOf(0) >= 0 || !contacts.hasValue(value)) {
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY);
        }
        contacts.put(lockOwner(access, channel), channel, value);
    }

    @DeleteMapping("/{channel}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @Transactional
    public void remove(@AuthenticationPrincipal Jwt access, @PathVariable String channel) {
        var owner = lockOwner(access, channel);
        var current = contacts.channels(owner);
        // Removing an unusable legacy value cannot reduce coverage. Only usable names cross modules.
        if (current.contains(channel)) {
            var remaining = current.stream().filter(name -> !name.equals(channel)).toArray(String[]::new);
            if (commitments.hasUncoveredTrade(owner, remaining)) {
                throw new ResponseStatusException(HttpStatus.CONFLICT);
            }
        }
        contacts.remove(owner, channel);
    }

    private UUID lockOwner(Jwt access, String channel) {
        if (!CHANNELS.contains(channel)) throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        return users.lock(UUID.fromString(access.getSubject()))
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.UNAUTHORIZED));
    }
}
