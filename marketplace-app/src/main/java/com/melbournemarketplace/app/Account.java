package com.melbournemarketplace.app;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.melbournemarketplace.user.UserAccounts;
import java.util.Optional;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

@JsonInclude(JsonInclude.Include.NON_NULL)
record Account(UUID userId, String displayName, String email, UUID defaultSuburbId) {
    static Account from(Optional<UserAccounts.Account> result) {
        var user = result.orElseThrow(() -> new ResponseStatusException(HttpStatus.UNAUTHORIZED));
        return new Account(user.userId(), user.displayName(), user.email(), user.defaultSuburbId());
    }
}
