package com.melbournemarketplace.common;

import java.util.UUID;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Update;

@Mapper
public interface Inbox {
    @Update("SET LOCAL lock_timeout = '500ms'")
    void limitLockWait();

    @Insert("""
            INSERT INTO inbox(consumer,event_id) VALUES(#{consumer},#{event})
            ON CONFLICT (consumer,event_id) DO NOTHING
            """)
    int record(String consumer, UUID event);
}
