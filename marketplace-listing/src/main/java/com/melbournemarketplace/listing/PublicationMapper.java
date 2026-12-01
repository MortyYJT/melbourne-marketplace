package com.melbournemarketplace.listing;

import java.util.UUID;
import org.apache.ibatis.annotations.*;

@Mapper
interface PublicationMapper {
    @Delete("""
            DELETE FROM idempotency_keys WHERE user_id=#{owner} AND route=#{route} AND request_key=#{key}
            AND status='COMPLETED' AND COALESCE(completed_at,created_at) < clock_timestamp()-interval '24 hours'
            """)
    int expire(@Param("owner") UUID owner, @Param("route") String route, @Param("key") UUID key);
    @Select("""
            SELECT user_id,route,request_key,listing_id,request_hash,status,claim_token,
                lease_until > clock_timestamp() AS lease_active,command_id,command_payload::text AS command_payload,
                response_status,response_body::text AS response_body
            FROM idempotency_keys WHERE user_id=#{owner} AND route=#{route} AND request_key=#{key} FOR UPDATE
            """)
    PublicationClaim lock(@Param("owner") UUID owner, @Param("route") String route, @Param("key") UUID key);
    @Insert("""
            INSERT INTO idempotency_keys (user_id,route,request_key,listing_id,request_hash,status,claim_token,
                lease_until,command_id,command_payload)
            VALUES (#{owner},#{route},#{key},#{id},#{hash},'IN_PROGRESS',#{token},clock_timestamp()+interval '30 seconds',
                #{command},CAST(#{payload} AS jsonb)) ON CONFLICT DO NOTHING
            """)
    int insert(@Param("owner") UUID owner, @Param("route") String route, @Param("key") UUID key,
               @Param("id") UUID id, @Param("hash") String hash, @Param("token") UUID token,
               @Param("command") UUID command, @Param("payload") String payload);
    @Update("""
            UPDATE idempotency_keys SET status='IN_PROGRESS',claim_token=#{token},lease_until=clock_timestamp()+interval '30 seconds'
            WHERE user_id=#{claim.userId} AND route=#{claim.route} AND request_key=#{claim.requestKey}
            """)
    int reclaim(@Param("claim") PublicationClaim claim, @Param("token") UUID token);
    @Update("""
            UPDATE idempotency_keys SET status='UNCERTAIN',lease_until=clock_timestamp()
            WHERE user_id=#{claim.userId} AND route=#{claim.route} AND request_key=#{claim.requestKey} AND claim_token=#{claim.claimToken}
            """)
    int uncertain(@Param("claim") PublicationClaim claim);
    @Update("""
            UPDATE idempotency_keys SET status='COMPLETED',completed_at=clock_timestamp(),response_status=#{status},response_body=CAST(#{body} AS jsonb)
            WHERE user_id=#{claim.userId} AND route=#{claim.route} AND request_key=#{claim.requestKey} AND claim_token=#{claim.claimToken}
            """)
    int complete(@Param("claim") PublicationClaim claim, @Param("status") int status, @Param("body") String body);
    @Update("""
            UPDATE listings SET status=CASE #{snapshot.status} WHEN 'ELIGIBLE' THEN 'AVAILABLE'
                WHEN 'INELIGIBLE' THEN 'OFFLINE' ELSE #{snapshot.status} END,
                tradability_version=#{snapshot.version},updated_at=#{snapshot.updatedAt}
            WHERE id=#{snapshot.listingId} AND tradability_version < #{snapshot.version}
            """)
    int project(@Param("snapshot") TradeApi.Snapshot snapshot);
}
