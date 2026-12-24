package com.melbournemarketplace.user;

import java.util.UUID;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;

@Mapper
interface UserMapper extends UserAccounts {
    @Override
    @Insert("""
            INSERT INTO users (id, email, password_hash, display_name, default_suburb_id)
            VALUES (#{id}, lower(btrim(#{email})), #{passwordHash}, #{displayName}, #{defaultSuburbId})
            """)
    void create(UUID id, String email, String passwordHash, String displayName, UUID defaultSuburbId);
}
