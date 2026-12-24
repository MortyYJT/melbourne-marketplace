package com.melbournemarketplace.user;

import java.util.Optional;
import java.util.UUID;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

@Mapper
interface UserMapper extends UserAccounts {
    @Override
    @Insert("""
            INSERT INTO users (id, email, password_hash, display_name, default_suburb_id)
            VALUES (#{id}, lower(btrim(#{email})), #{passwordHash}, #{displayName}, #{defaultSuburbId})
            """)
    void create(UUID id, String email, String passwordHash, String displayName, UUID defaultSuburbId);

    @Override
    @Select("SELECT id AS user_id, display_name, email, default_suburb_id FROM users WHERE id=#{id}")
    Optional<Account> account(UUID id);

    @Override
    @Select("SELECT id AS user_id, password_hash FROM users WHERE lower(email)=lower(#{email})")
    Optional<Login> login(String email);

    @Override
    @Update("""
            UPDATE users SET display_name=coalesce(#{displayName},display_name),
                             default_suburb_id=coalesce(#{defaultSuburbId},default_suburb_id),
                             updated_at=clock_timestamp()
            WHERE id=#{id}
            """)
    void updateProfile(UUID id, String displayName, UUID defaultSuburbId);

    @Override
    @Select("SELECT id FROM users WHERE id=#{id} FOR UPDATE")
    Optional<UUID> lock(UUID id);
}
