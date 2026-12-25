package com.melbournemarketplace.user;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

@Mapper
public interface RefreshSessions {
    @Insert("INSERT INTO refresh_families(id,user_id) VALUES (#{family},#{user})")
    void create(UUID family, UUID user);

    @Insert("""
            INSERT INTO refresh_tokens(token_hash,family_id,issued_at,expires_at)
            SELECT #{digest}, #{family}, issued, issued + interval '336 hours'
            FROM (SELECT clock_timestamp() AS issued) AS issuance
            """)
    void issue(UUID family, String digest);

    record Family(UUID id, UUID userId, boolean revoked) {}
    record Token(boolean consumed, Instant expiresAt, Instant checkedAt) {}

    // Locate the owner by digest, but read no mutable token state before the lock.
    @Select("""
            SELECT id, user_id, revoked_at IS NOT NULL AS revoked
              FROM refresh_families
             WHERE id=(SELECT family_id FROM refresh_tokens WHERE token_hash=#{digest})
             FOR UPDATE
            """)
    Optional<Family> lock(String digest);

    @Select("""
            SELECT consumed_at IS NOT NULL AS consumed, expires_at, clock_timestamp() AS checked_at
              FROM refresh_tokens WHERE token_hash=#{digest} AND family_id=#{family}
            """)
    Optional<Token> token(UUID family, String digest);

    @Update("UPDATE refresh_tokens SET consumed_at=#{checkedAt} WHERE token_hash=#{digest}")
    void consume(String digest, Instant checkedAt);

    @Update("UPDATE refresh_families SET revoked_at=clock_timestamp() WHERE id=#{id} AND revoked_at IS NULL")
    void revoke(UUID id);
}
