package com.melbournemarketplace.user;

import java.time.Instant;
import java.util.UUID;

record UserAccount(UUID id, String email, String passwordHash, String displayName,
                   String defaultSuburb, Instant createdAt) {}
