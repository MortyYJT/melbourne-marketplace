package com.melbournemarketplace.user;

import java.util.UUID;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;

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
}
