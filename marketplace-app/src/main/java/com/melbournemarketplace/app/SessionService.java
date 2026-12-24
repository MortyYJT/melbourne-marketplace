package com.melbournemarketplace.app;

import com.melbournemarketplace.common.Ids;
import com.melbournemarketplace.user.RefreshSessions;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import org.redisson.api.RedissonClient;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@Transactional
class SessionService {
    private final RefreshSessions sessions;
    private final SessionTokens tokens;
    private final RedissonClient redis;

    SessionService(RefreshSessions sessions, SessionTokens tokens, RedissonClient redis) {
        this.sessions = sessions;
        this.tokens = tokens;
        this.redis = redis;
    }

    record Issued(String refresh, SessionTokens.Session session) {}

    public Issued open(UUID user) {
        var family = Ids.newId();
        sessions.create(family, user);
        return issue(family, user);
    }

    private Issued issue(UUID family, UUID user) {
        var raw = SessionTokens.randomRefresh();
        sessions.issue(family, SessionTokens.digest(raw));
        return new Issued(raw, tokens.sign(user, family, raw));
    }

    public Optional<Issued> rotate(String digest) {
        var family = sessions.lock(digest).orElse(null);
        if (family == null || family.revoked()) return Optional.empty();
        var token = sessions.token(family.id(), digest).orElse(null);
        if (token == null) return Optional.empty();
        if (token.consumed()) {
            sessions.revoke(family.id());
            // Return normally so the revocation commits before the controller emits 401.
            return Optional.empty();
        }
        if (!token.checkedAt().isBefore(token.expiresAt())) return Optional.empty();
        sessions.consume(digest, token.checkedAt());
        return Optional.of(issue(family.id(), family.userId()));
    }

    public boolean logout(String digest, Jwt access) {
        var family = sessions.lock(digest).orElse(null);
        if (family == null || !family.id().toString().equals(access.getClaims().get("sid"))
                || !family.userId().toString().equals(access.getSubject())) {
            return false;
        }
        var token = sessions.token(family.id(), digest).orElse(null);
        if (token == null) return false;
        if (!token.consumed() && !token.checkedAt().isBefore(token.expiresAt())) return false;
        // A rotation may have won the lock. Revoke the family and the presented bearer even then.
        sessions.revoke(family.id());
        var remaining = Duration.between(Instant.now(), access.getExpiresAt());
        if (remaining.toMillis() > 0) {
            redis.getBucket(RevocationFilter.PREFIX + access.getId()).set("1", remaining);
        }
        return !token.consumed() && !family.revoked();
    }
}
