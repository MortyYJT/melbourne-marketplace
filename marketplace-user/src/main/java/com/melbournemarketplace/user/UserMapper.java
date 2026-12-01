package com.melbournemarketplace.user;

import java.util.UUID;
import org.apache.ibatis.annotations.*;

@Mapper
interface UserMapper {
    @Insert("""
            INSERT INTO users (id, email, password_hash, display_name, created_at)
            VALUES (#{id}, #{email}, #{passwordHash}, #{displayName}, #{createdAt})
            ON CONFLICT (lower(email)) DO NOTHING
            """)
    int insert(UserAccount account);

    @Select("SELECT * FROM users WHERE lower(email) = lower(#{email})")
    UserAccount findByEmail(String email);

    @Select("SELECT * FROM users WHERE id = #{id}")
    UserAccount findById(UUID id);

    @Update("""
            UPDATE users SET
                display_name = CASE WHEN #{namePresent} THEN #{displayName} ELSE display_name END,
                default_suburb = CASE WHEN #{suburbPresent} THEN #{defaultSuburb} ELSE default_suburb END
            WHERE id = #{id}
            """)
    int updateProfile(@Param("id") UUID id, @Param("namePresent") boolean namePresent,
                      @Param("displayName") String displayName,
                      @Param("suburbPresent") boolean suburbPresent,
                      @Param("defaultSuburb") String defaultSuburb);
}
