package com.melbournemarketplace.trade;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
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
                (#{trade},#{owner},#{channel},#{now})
            </foreach>
            </script>
            """)
    void grant(UUID trade, UUID owner, List<String> channels, Instant now);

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

    @Select("SELECT listing_id,buyer_id,seller_id FROM trades WHERE id=#{id}")
    Optional<OfferNegotiations.Parties> locate(UUID id);

    @Select("SELECT channel FROM trade_contact_grants WHERE trade_id=#{trade} AND owner_id=#{owner}")
    List<String> granted(UUID trade, UUID owner);

    record Active(UUID id, UUID offerId, UUID buyerId, UUID sellerId, long listingVersionNo,
                  long version, int acceptedRound, String status, Instant reservationDueAt, Instant reservedAt,
                  Instant buyerConfirmedAt, Instant sellerConfirmedAt, Instant completionDueAt) {}

    // The listing pointer is locked. Acquire the old selection and proposed offer in one ordered query.
    @Select("""
            SELECT id,buyer_id,seller_id,listing_version_no,status,version,current_round,expires_at
            FROM offers WHERE listing_id=#{listing} AND
              (id=#{target} OR id=(SELECT offer_id FROM trades WHERE listing_id=#{listing} AND id=#{active}))
            ORDER BY id FOR UPDATE
            """)
    List<OfferNegotiations.State> lockOffers(UUID listing, UUID target, UUID active);

    @Select("""
            SELECT t.id,t.offer_id,t.buyer_id,t.seller_id,t.listing_version_no,t.version,t.accepted_round,
                   t.status,t.reservation_due_at,t.reserved_at,t.buyer_confirmed_at,t.seller_confirmed_at,t.completion_due_at
            FROM trades t JOIN offer_rounds r ON r.offer_id=t.offer_id AND r.round_no=t.accepted_round
            WHERE t.listing_id=#{listing} AND t.id=#{trade} AND t.amount_cents=r.amount_cents AND r.actor_id=t.buyer_id
            FOR UPDATE OF t
            """)
    Optional<Active> lockTrade(UUID listing, UUID trade);

    @Update("""
            UPDATE trades SET status='RESERVED',version=version+1,reserved_at=#{now},updated_at=#{now}
            WHERE id=#{active.id} AND version=#{active.version} AND status='PENDING_CONFIRMATION'
              AND reservation_due_at=#{active.reservationDueAt} AND reservation_due_at>#{now}
            """)
    int confirm(Active active, Instant now);

    @Insert("""
            INSERT INTO trade_status_history(trade_id,trade_version,from_status,to_status,action,actor_type,actor_id,
                                             trigger_source,correlation_id,occurred_at)
            VALUES (#{trade},#{version},'PENDING_CONFIRMATION','RESERVED','CONFIRM_RESERVATION','BUYER',#{buyer},
                    'HTTP',#{trace},#{now})
            """)
    void confirmed(UUID trade, long version, UUID buyer, String trace, Instant now);

    @Update("""
            UPDATE trades SET status='EXPIRED',version=version+1,ended_at=#{now},updated_at=#{now},
                              end_reason='RESERVATION_TIMEOUT'
            WHERE id=#{active.id} AND version=#{active.version} AND status='PENDING_CONFIRMATION'
              AND reservation_due_at=#{active.reservationDueAt} AND reservation_due_at<=#{now}
            """)
    int expire(Active active, Instant now);

    @Insert("""
            INSERT INTO trade_status_history(trade_id,trade_version,from_status,to_status,action,actor_type,
                                             trigger_source,reason,correlation_id,occurred_at)
            VALUES (#{trade},#{version},'PENDING_CONFIRMATION','EXPIRED','EXPIRE','SYSTEM',
                    #{source},'RESERVATION_TIMEOUT',#{trace},#{now})
            """)
    void expired(UUID trade, long version, String source, String trace, Instant now);

    @Update("""
            UPDATE trades SET status='CANCELLED',version=version+1,ended_at=#{now},updated_at=#{now},
                              end_actor_id=#{actor},end_reason=#{code}
            WHERE id=#{active.id} AND version=#{active.version} AND status=#{active.status}
              AND (status='RESERVED' OR (status='PENDING_CONFIRMATION' AND reservation_due_at>#{now}))
            """)
    int cancel(Active active, UUID actor, String code, Instant now);

    @Insert("""
            INSERT INTO trade_status_history(trade_id,trade_version,from_status,to_status,action,actor_type,
                                             actor_id,trigger_source,reason,correlation_id,occurred_at)
            VALUES (#{active.id},#{active.version}+1,#{active.status},'CANCELLED',#{action},#{role},
                    #{actor},'HTTP',#{reason},#{trace},#{now})
            """)
    void cancelled(Active active, String action, String role, UUID actor, String reason, String trace, Instant now);
}
