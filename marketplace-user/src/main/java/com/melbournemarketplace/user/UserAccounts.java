package com.melbournemarketplace.user;

import java.util.UUID;

public interface UserAccounts {
    void create(UUID id, String email, String passwordHash, String displayName, UUID defaultSuburbId);
}
