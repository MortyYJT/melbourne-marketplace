package com.melbournemarketplace.user;

import com.melbournemarketplace.common.BusinessException;
import com.melbournemarketplace.common.ErrorCode;
import com.melbournemarketplace.common.Ids;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.util.Base64;
import java.util.HexFormat;
import java.util.UUID;
import org.redisson.api.RedissonClient;
import org.redisson.client.codec.StringCodec;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

@Service
class AuthenticationService {
    private final UserMapper users;
    private final RefreshMapper refresh;
    private final PasswordEncoder passwords;
    private final TokenIssuer issuer;
    private final RedissonClient redis;
    private final Clock clock;
    private final TransactionTemplate transactions;
    private final SecureRandom random = new SecureRandom();
    private final String dummyPasswordHash;

    AuthenticationService(UserMapper users, RefreshMapper refresh, PasswordEncoder passwords,
                          TokenIssuer issuer, RedissonClient redis, Clock clock,
                          PlatformTransactionManager transactionManager) {
        this.users = users;
        this.refresh = refresh;
        this.passwords = passwords;
        this.issuer = issuer;
        this.redis = redis;
        this.clock = clock;
        this.transactions = new TransactionTemplate(transactionManager);
        dummyPasswordHash = passwords.encode(UUID.randomUUID().toString());
    }

    UserProfiles.PrivateProfile register(String email, String password, String displayName) {
        var user = new UserAccount(Ids.newId(), email, passwords.encode(password), displayName, null, clock.instant());
        if (users.insert(user) == 0) {
            throw new BusinessException(ErrorCode.CONFLICT, "An account with this email already exists.");
        }
        return UserProfiles.view(users.findById(user.id()));
    }

    public TokenIssuer.TokenPair login(String email, String password) {
        var user = users.findByEmail(email);
        // Unknown users still pay the BCrypt cost, reducing account-enumeration timing differences.
        boolean matches = passwords.matches(password, user == null ? dummyPasswordHash : user.passwordHash());
        if (user == null || !matches) {
            throw new BusinessException(ErrorCode.UNAUTHENTICATED, "Invalid email or password.");
        }
        return transactions.execute(status -> {
            UUID familyId = Ids.newId();
            refresh.insertFamily(familyId, user.id());
            return newPair(user.id(), familyId);
        });
    }

    // A reuse rejection must commit family revocation rather than roll it back with the 401.
    @Transactional(noRollbackFor = BusinessException.class)
    public TokenIssuer.TokenPair rotate(String rawToken) {
        String hash = hash(rawToken);
        var token = token(hash);
        var family = refresh.lockFamily(token.familyId());
        // Re-read after the family lock: another rotation may have consumed this token while we waited.
        token = token(hash);
        if (family.revokedAt() != null) throw invalidRefresh();
        if (token.consumedAt() != null) {
            refresh.revoke(family.id(), clock.instant());
            throw invalidRefresh();
        }
        if (!token.expiresAt().isAfter(clock.instant())) throw invalidRefresh();
        refresh.consume(hash, clock.instant());
        return newPair(family.userId(), family.id());
    }

    @Transactional
    public void logout(Jwt jwt, String rawToken) {
        var token = token(hash(rawToken));
        var family = refresh.lockFamily(token.familyId());
        if (!family.userId().toString().equals(jwt.getSubject())) throw invalidRefresh();
        refresh.revoke(family.id(), clock.instant());
        Duration remaining = Duration.between(clock.instant(), jwt.getExpiresAt());
        if (remaining.isPositive()) {
            redis.getBucket("auth:deny:" + jwt.getId(), StringCodec.INSTANCE).set("1", remaining);
        }
    }

    private TokenIssuer.TokenPair newPair(UUID userId, UUID familyId) {
        byte[] bytes = new byte[32];
        random.nextBytes(bytes);
        String raw = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
        refresh.insertToken(hash(raw), familyId, clock.instant().plus(Duration.ofDays(14)));
        return issuer.issue(userId, raw);
    }

    private RefreshMapper.Token token(String hash) {
        var token = refresh.findToken(hash);
        if (token == null) throw invalidRefresh();
        return token;
    }

    private BusinessException invalidRefresh() {
        return new BusinessException(ErrorCode.UNAUTHENTICATED, "Invalid refresh token.");
    }

    private String hash(String raw) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(raw.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException("SHA-256 is required by the JDK", exception);
        }
    }
}
