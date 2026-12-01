package com.melbournemarketplace.listing;

import java.util.UUID;
import org.apache.ibatis.annotations.*;

@Mapper
interface IdempotencyMapper {
    @Delete("""
            DELETE FROM idempotency_keys WHERE user_id=#{owner} AND request_key=#{key}
                AND route='POST /api/v1/listings' AND status='COMPLETED'
                AND COALESCE(completed_at,created_at) < clock_timestamp() - interval '24 hours'
            """)
    int expireCompleted(@Param("owner") UUID owner, @Param("key") UUID key);

    @Insert("""
            INSERT INTO idempotency_keys (user_id, route, request_key, listing_id, request_hash,
                status, claim_token, lease_until)
            VALUES (#{owner}, 'POST /api/v1/listings', #{key}, #{listingId}, #{hash},
                'IN_PROGRESS', #{token}, clock_timestamp() + interval '30 seconds')
            ON CONFLICT DO NOTHING
            """)
    int insert(@Param("owner") UUID owner, @Param("key") UUID key, @Param("listingId") UUID listingId,
               @Param("hash") String hash, @Param("token") UUID token);

    @Select("""
            SELECT user_id, request_key, listing_id, request_hash, status, claim_token,
                lease_until > clock_timestamp() AS lease_active, response_body::text AS response_body
            FROM idempotency_keys WHERE user_id=#{owner} AND request_key=#{key}
                AND route='POST /api/v1/listings' FOR UPDATE
            """)
    IdempotencyRecord lock(@Param("owner") UUID owner, @Param("key") UUID key);

    @Update("""
            UPDATE idempotency_keys SET status='IN_PROGRESS', claim_token=#{token},
                lease_until=clock_timestamp() + interval '30 seconds'
            WHERE user_id=#{owner} AND request_key=#{key} AND route='POST /api/v1/listings'
            """)
    int reclaim(@Param("owner") UUID owner, @Param("key") UUID key, @Param("token") UUID token);

    @Update("""
            UPDATE idempotency_keys SET status='COMPLETED', response_status=201, completed_at=clock_timestamp(), response_body=CAST(#{body} AS jsonb)
            WHERE user_id=#{owner} AND request_key=#{key} AND route='POST /api/v1/listings'
                AND claim_token=#{token}
            """)
    int complete(@Param("owner") UUID owner, @Param("key") UUID key,
                 @Param("token") UUID token, @Param("body") String body);
}
