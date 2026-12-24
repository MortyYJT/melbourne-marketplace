package com.melbournemarketplace.user;

import java.util.List;
import java.util.UUID;
import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Select;

@Mapper
public interface UserContacts {
    record Contact(String channel, String value) {}

    @Select("SELECT contact_has_value(#{value})")
    boolean hasValue(String value);

    @Select("""
            SELECT channel, contact_value AS value FROM user_contacts
            WHERE user_id=#{owner} AND contact_has_value(contact_value) ORDER BY channel
            """)
    List<Contact> list(UUID owner);

    @Select("SELECT id FROM users WHERE id=#{owner} FOR SHARE")
    UUID lockForRead(UUID owner);

    @Select("""
            SELECT channel,contact_value AS value FROM user_contacts
            WHERE user_id=#{owner} AND contact_has_value(contact_value)
              AND channel=ANY(#{grants,typeHandler=org.apache.ibatis.type.ArrayTypeHandler})
            ORDER BY channel
            """)
    List<Contact> authorized(UUID owner, String[] grants);

    @Insert("""
            INSERT INTO user_contacts(user_id,channel,contact_value) VALUES (#{owner},#{channel},#{value})
            ON CONFLICT (user_id,channel) DO UPDATE
            SET contact_value=excluded.contact_value, updated_at=clock_timestamp()
            WHERE user_contacts.contact_value IS DISTINCT FROM excluded.contact_value
            """)
    void put(UUID owner, String channel, String value);

    @Select("""
            <script>
            SELECT id FROM users WHERE id IN
            <foreach collection="ids" item="id" open="(" separator="," close=")">#{id}</foreach>
            ORDER BY id FOR UPDATE
            </script>
            """)
    List<UUID> lockOwners(List<UUID> ids);

    @Select("SELECT channel FROM user_contacts WHERE user_id=#{owner} AND contact_has_value(contact_value)")
    List<String> channels(UUID owner);

    @Delete("DELETE FROM user_contacts WHERE user_id=#{owner} AND channel=#{channel}")
    void remove(UUID owner, String channel);
}
