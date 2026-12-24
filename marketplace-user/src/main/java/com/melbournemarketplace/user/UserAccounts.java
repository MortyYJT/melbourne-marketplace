package com.melbournemarketplace.user;

import java.util.Optional;
import java.util.UUID;

public interface UserAccounts {
    void create(UUID id, String email, String passwordHash, String displayName, UUID defaultSuburbId);

    record Account(UUID userId, String displayName, String email, UUID defaultSuburbId) {}
    record Login(UUID userId, String passwordHash) {}

    Optional<Account> account(UUID id);

    Optional<Login> login(String email);

    void updateProfile(UUID id, String displayName, UUID defaultSuburbId);

    /** Serialize contact changes and grant decisions on this owner until the transaction ends. */
    Optional<UUID> lock(UUID id);
}
