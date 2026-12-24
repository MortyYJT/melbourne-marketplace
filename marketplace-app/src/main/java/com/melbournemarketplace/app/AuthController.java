package com.melbournemarketplace.app;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.JsonNode;
import com.melbournemarketplace.common.Ids;
import com.melbournemarketplace.user.RefreshSessions;
import com.melbournemarketplace.user.UserAccounts;
import jakarta.validation.Validator;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/api/v1")
class AuthController {
    private final UserAccounts users;
    private final PasswordEncoder passwords;
    private final Validator validator;
    private final SessionTokens tokens;
    private final RefreshSessions families;
    private final TransactionTemplate transactions;
    private final String dummyHash;

    AuthController(UserAccounts users, PasswordEncoder passwords, Validator validator, SessionTokens tokens,
                   RefreshSessions families, TransactionTemplate transactions) {
        this.users = users;
        this.passwords = passwords;
        this.validator = validator;
        this.tokens = tokens;
        this.families = families;
        this.transactions = transactions;
        // Unknown accounts still pay the cost of a BCrypt comparison.
        this.dummyHash = passwords.encode(UUID.randomUUID().toString());
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    record Account(UUID userId, String displayName, String email, UUID defaultSuburbId) {}

    private record Credentials(@NotBlank @Email String email, @NotBlank String password) {}

    private Credentials credentials(JsonNode body, boolean registration) {
        if (!body.isObject() || body.size() != (registration ? 3 : 2)
                || !body.path("email").isTextual() || !body.path("password").isTextual()
                || registration && !body.path("displayName").isTextual()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        }
        var value = new Credentials(body.get("email").textValue().strip(), body.get("password").textValue());
        // BCrypt accepts at most 72 bytes, independent of the character count.
        if (!validator.validate(value).isEmpty() || value.password().getBytes(StandardCharsets.UTF_8).length > 72
                || registration && body.get("displayName").textValue().isBlank()) {
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY);
        }
        return value;
    }

    @PostMapping("/auth/register")
    @ResponseStatus(HttpStatus.CREATED)
    Account register(@RequestBody JsonNode body) {
        var credentials = credentials(body, true);
        var id = Ids.newId();
        var hash = passwords.encode(credentials.password());
        return transactions.execute(status -> {
            users.create(id, credentials.email(), hash, body.get("displayName").textValue().strip(), null);
            return account(id);
        });
    }

    @GetMapping("/users/me")
    Account me(@AuthenticationPrincipal Jwt access) {
        return account(UUID.fromString(access.getSubject()));
    }

    private Account account(UUID id) {
        var user = users.account(id).orElseThrow(() -> new ResponseStatusException(HttpStatus.UNAUTHORIZED));
        return new Account(user.userId(), user.displayName(), user.email(), user.defaultSuburbId());
    }

    @PostMapping("/auth/login")
    ResponseEntity<SessionTokens.Session> login(@RequestBody JsonNode body) {
        var credentials = credentials(body, false);
        var login = users.login(credentials.email());
        var hash = login.map(UserAccounts.Login::passwordHash).orElse(dummyHash);
        if (!passwords.matches(credentials.password(), hash) || login.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED);
        }
        var user = login.get().userId();
        var family = Ids.newId();
        var refresh = SessionTokens.randomRefresh();
        return transactions.execute(status -> {
            families.create(family, user);
            families.issue(family, SessionTokens.digest(refresh));
            return session(user, family, refresh);
        });
    }

    private ResponseEntity<SessionTokens.Session> session(UUID user, UUID family, String refresh) {
        return ResponseEntity.ok().header(HttpHeaders.SET_COOKIE, SessionTokens.cookie(refresh).toString())
                .body(tokens.sign(user, family, refresh));
    }
}
