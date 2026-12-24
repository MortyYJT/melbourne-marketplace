package com.melbournemarketplace.user;

import java.time.Instant;
import java.util.UUID;
import org.apache.ibatis.annotations.*;

@Mapper
interface RefreshMapper {
    record Family(UUID id, UUID userId, Instant revokedAt) {}
    record Token(String tokenHash, UUID familyId, Instant expiresAt, Instant consumedAt) {}

    @Insert("INSERT INTO refresh_families (id, user_id) VALUES (#{id}, #{userId})")
    void insertFamily(@Param("id") UUID id, @Param("userId") UUID userId);

    @Insert("""
            INSERT INTO refresh_tokens (token_hash, family_id, expires_at)
            VALUES (#{hash}, #{familyId}, #{expiresAt})
            """)
    void insertToken(@Param("hash") String hash, @Param("familyId") UUID familyId,
                     @Param("expiresAt") Instant expiresAt);

    @Select("SELECT * FROM refresh_tokens WHERE token_hash = #{hash}")
    Token findToken(String hash);

    // Drop the session-cached token so the post-lock read observes a competing rotation.
    @Options(flushCache = Options.FlushCachePolicy.TRUE)
    @Select("SELECT * FROM refresh_families WHERE id = #{id} FOR UPDATE")
    Family lockFamily(UUID id);

    @Update("UPDATE refresh_tokens SET consumed_at = #{now} WHERE token_hash = #{hash}")
    void consume(@Param("hash") String hash, @Param("now") Instant now);

    @Update("UPDATE refresh_families SET revoked_at = #{now} WHERE id = #{id} AND revoked_at IS NULL")
    void revoke(@Param("id") UUID id, @Param("now") Instant now);
}
