package com.melbournemarketplace.app;

import com.melbournemarketplace.common.Ids;
import com.melbournemarketplace.user.RefreshSessions;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import org.redisson.api.RedissonClient;
import org.redisson.client.codec.StringCodec;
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
        return closeFamily(digest, access, false);
    }

    public boolean retryLogout(String digest, Jwt access) {
        return closeFamily(digest, access, true);
    }

    private boolean closeFamily(String digest, Jwt access, boolean retry) {
        var family = sessions.lock(digest).orElse(null);
        if (family == null || !family.id().toString().equals(access.getClaims().get("sid"))
                || !family.userId().toString().equals(access.getSubject())) {
            return false;
        }
        var token = sessions.token(family.id(), digest).orElse(null);
        if (token == null) return false;
        if (!token.consumed() && !token.checkedAt().isBefore(token.expiresAt())) return false;
        boolean current = !token.consumed() && !family.revoked();
        if (retry && !current) return false;

        // A Redis write can outlive a failed commit. Bind its value to this exact pair of credentials.
        var denial = redis.<String>getBucket(RevocationFilter.PREFIX + access.getId(), StringCodec.INSTANCE);
        var marker = SessionTokens.digest(access.getTokenValue() + ":" + digest);
        if (retry && !marker.equals(denial.get())) return false;

        // Normal logout must still revoke the family if a competing rotation won the lock.
        var remaining = Duration.between(Instant.now(), access.getExpiresAt());
        if (!remaining.isPositive()) return false;
        sessions.revoke(family.id());
        // Redisson truncates sub-millisecond durations. Round up through the last valid instant.
        denial.set(marker, remaining.plusNanos(999_999));
        return current;
    }
}
