package com.melbournemarketplace.user;

import com.melbournemarketplace.common.BusinessException;
import com.melbournemarketplace.common.ErrorCode;
import java.time.Instant;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
class UserProfiles {
    record PrivateProfile(UUID id, String email, String displayName, String defaultSuburb, Instant createdAt) {}
    record PublicProfile(UUID id, String displayName, String defaultSuburb, Instant createdAt) {}
    private final UserMapper users;

    UserProfiles(UserMapper users) { this.users = users; }

    PrivateProfile privateProfile(UUID id) { return view(account(id)); }

    PublicProfile publicProfile(UUID id) {
        var account = account(id);
        return new PublicProfile(account.id(), account.displayName(), account.defaultSuburb(), account.createdAt());
    }

    @Transactional
    public PrivateProfile patch(UUID id, ProfilePatch patch) {
        if (users.updateProfile(id, patch.namePresent(), patch.displayName(),
                patch.suburbPresent(), patch.defaultSuburb()) == 0) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "User not found.");
        }
        return privateProfile(id);
    }

    private UserAccount account(UUID id) {
        var account = users.findById(id);
        if (account == null) throw new BusinessException(ErrorCode.NOT_FOUND, "User not found.");
        return account;
    }

    static PrivateProfile view(UserAccount account) {
        return new PrivateProfile(account.id(), account.email(), account.displayName(),
                account.defaultSuburb(), account.createdAt());
    }
}
