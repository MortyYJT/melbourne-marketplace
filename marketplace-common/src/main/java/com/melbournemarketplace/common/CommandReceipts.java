package com.melbournemarketplace.common;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

@Mapper
public interface CommandReceipts {
    record Key(UUID userId, String operation, String requestKey) {}
    record Receipt(String requestHash, String status, UUID claimToken, Instant leaseUntil,
                   UUID resourceId, Integer responseCode, String responseBody) {}

    String SCOPE = " user_id=#{key.userId} AND operation=#{key.operation} AND request_key=#{key.requestKey} ";
    String READ = """
            SELECT request_hash,status,claim_token,lease_until,resource_id,response_code,response_body::text
              FROM idempotency_keys WHERE
            """ + SCOPE;

    @Select(READ)
    Optional<Receipt> find(@Param("key") Key key);

    @Select(READ + "FOR UPDATE")
    Optional<Receipt> lock(@Param("key") Key key);

    @Select(READ + "FOR UPDATE SKIP LOCKED")
    Optional<Receipt> tryLock(@Param("key") Key key);

    @Select("SELECT clock_timestamp()")
    Instant now();

    @Insert("""
            INSERT INTO idempotency_keys(user_id,operation,request_key,request_hash,status,claim_token,
                                        lease_until,expires_at)
            VALUES (#{key.userId},#{key.operation},#{key.requestKey},#{hash},'IN_PROGRESS',#{token},
                    clock_timestamp()+interval '30 seconds',clock_timestamp()+interval '24 hours')
            ON CONFLICT DO NOTHING
            """)
    int insert(Key key, String hash, UUID token);

    @Update("""
            UPDATE idempotency_keys SET claim_token=#{token},lease_until=clock_timestamp()+interval '30 seconds'
            WHERE request_hash=#{hash} AND status='IN_PROGRESS' AND lease_until<=clock_timestamp() AND
            """ + SCOPE)
    int reclaim(Key key, String hash, UUID token);

    @Update("""
            UPDATE idempotency_keys SET status='COMPLETED',claim_token=NULL,lease_until=NULL,
                  resource_id=#{resource},response_code=#{code},response_body=#{body}::jsonb,
                  expires_at=clock_timestamp()+interval '24 hours'
            WHERE status='IN_PROGRESS' AND request_hash=#{hash} AND claim_token=#{token}
              AND lease_until>clock_timestamp() AND
            """ + SCOPE)
    int complete(Key key, String hash, UUID token, UUID resource, int code, String body);

    @Update("""
            UPDATE idempotency_keys SET lease_until=clock_timestamp()
            WHERE status='IN_PROGRESS' AND claim_token=#{token} AND
            """ + SCOPE)
    int release(Key key, UUID token);
}
