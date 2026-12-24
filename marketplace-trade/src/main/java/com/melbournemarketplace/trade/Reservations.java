package com.melbournemarketplace.trade;

import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

@Mapper
public interface Reservations {
    @Update("""
            UPDATE offers SET status='ACCEPTED',version=version+1,updated_at=#{now}
            WHERE id=#{id} AND version=#{version} AND status='PENDING_SELLER' AND expires_at>#{now}
            """)
    int accept(UUID id, long version, Instant now);

    @Insert("""
            INSERT INTO trades(id,listing_id,offer_id,buyer_id,seller_id,listing_version_no,amount_cents,
                               accepted_round,status,created_at,updated_at,reservation_due_at)
            SELECT #{trade},o.listing_id,o.id,o.buyer_id,o.seller_id,o.listing_version_no,r.amount_cents,
                   o.current_round,'PENDING_CONFIRMATION',#{now},#{now},#{due}
            FROM offers o JOIN offer_rounds r ON r.offer_id=o.id AND r.round_no=o.current_round
            WHERE o.id=#{offer} AND o.status='ACCEPTED'
            """)
    int create(UUID trade, UUID offer, Instant now, Instant due);

    @Insert("""
            <script>
            INSERT INTO trade_contact_grants(trade_id,owner_id,channel,granted_at) VALUES
            <foreach collection="channels" item="channel" separator=",">
                (#{trade},#{seller},#{channel},#{now})
            </foreach>
            </script>
            """)
    void grant(UUID trade, UUID seller, List<String> channels, Instant now);

    @Insert("""
            INSERT INTO trade_status_history(trade_id,trade_version,to_status,action,actor_type,actor_id,
                                             trigger_source,correlation_id,occurred_at)
            VALUES (#{trade},1,'PENDING_CONFIRMATION','ACCEPT','SELLER',#{seller},'HTTP',#{trace},#{now})
            """)
    void accepted(UUID trade, UUID seller, String trace, Instant now);

    @Select("""
            SELECT EXISTS(SELECT FROM trades WHERE id=#{trade} AND offer_id=#{offer} AND seller_id=#{seller}
                          AND accepted_round=#{round} AND listing_version_no=#{version})
            """)
    boolean belongsTo(UUID trade, UUID offer, UUID seller, long round, long version);
}
