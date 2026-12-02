package com.melbournemarketplace.trade;

import java.util.UUID;
import org.apache.ibatis.annotations.*;

@Mapper
interface OfferClaimMapper {
    @Delete("""
            DELETE FROM idempotency_keys WHERE user_id=#{user} AND route=#{route} AND request_key=#{key}
            AND status='COMPLETED' AND completed_at < clock_timestamp()-interval '24 hours'
            """) int expire(@Param("user") UUID user,@Param("route") String route,@Param("key") UUID key);
    @Insert("""
            INSERT INTO idempotency_keys(user_id,route,request_key,request_hash,status,claim_token,lease_until)
            VALUES(#{user},#{route},#{key},#{hash},'IN_PROGRESS',#{token},clock_timestamp()+interval '30 seconds')
            ON CONFLICT DO NOTHING
            """)
    int insert(@Param("user") UUID user,@Param("route") String route,@Param("key") UUID key,
               @Param("hash") String hash,@Param("token") UUID token);
    @Select("""
            SELECT user_id,route,request_key,request_hash,status,claim_token,lease_until > clock_timestamp() AS lease_active,
                   response_status,response_body::text,response_location
            FROM idempotency_keys WHERE user_id=#{user} AND route=#{route} AND request_key=#{key} FOR UPDATE
            """) OfferClaim lock(@Param("user") UUID user,@Param("route") String route,@Param("key") UUID key);
    @Update("""
            UPDATE idempotency_keys SET claim_token=#{token},lease_until=clock_timestamp()+interval '30 seconds'
            WHERE user_id=#{claim.userId} AND route=#{claim.route} AND request_key=#{claim.requestKey}
            """) int reclaim(@Param("claim") OfferClaim claim,@Param("token") UUID token);
    @Update("""
            UPDATE idempotency_keys SET status='COMPLETED',response_status=#{result.status},response_body=CAST(#{result.body} AS jsonb),
                   response_location=#{result.location},completed_at=clock_timestamp()
            WHERE user_id=#{claim.userId} AND route=#{claim.route} AND request_key=#{claim.requestKey} AND claim_token=#{claim.claimToken}
            """) int complete(@Param("claim") OfferClaim claim,@Param("result") OfferExecution.Result result);
}
