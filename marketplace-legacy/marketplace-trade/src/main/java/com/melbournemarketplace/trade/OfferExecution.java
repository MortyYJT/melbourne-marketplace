package com.melbournemarketplace.trade;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.melbournemarketplace.common.MessageTelemetry;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.melbournemarketplace.common.BusinessException;
import com.melbournemarketplace.common.CorrelationIdFilter;
import com.melbournemarketplace.common.ErrorCode;
import com.melbournemarketplace.common.Ids;
import java.time.Duration;
import java.util.Map;
import java.util.UUID;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
class OfferExecution {
    enum Operation { SUBMIT, ACCEPT, REJECT, WITHDRAW }
    private final OfferMapper offers;
    private final TradabilityMapper authority;
    private final TradabilityService tradability;
    private final ClaimMapper claims;
    private final ObjectMapper json;
    private final MessageTelemetry telemetry;
    private final Duration reservationTtl;
    OfferExecution(OfferMapper offers,TradabilityMapper authority,TradabilityService tradability,
                   ClaimMapper claims,ObjectMapper json,MessageTelemetry telemetry,@Value("${marketplace.trade.reservation-ttl:30m}") Duration reservationTtl) {
        this.telemetry=telemetry; this.offers=offers; this.authority=authority; this.tradability=tradability;
        this.claims=claims; this.json=json; this.reservationTtl=reservationTtl;
    }
    @Transactional(rollbackFor=JsonProcessingException.class)
    public CommandResult execute(OfferClaim claim,Operation operation,UUID id,Long amount) throws JsonProcessingException {
        var current=claims.lock(claim.userId(),claim.route(),claim.requestKey());
        if (!current.status().equals("IN_PROGRESS") || !current.claimToken().equals(claim.claimToken()) || !current.leaseActive())
            throw new BusinessException(ErrorCode.REQUEST_IN_PROGRESS,"Execution claim has expired; retry with the same key.");
        // Hold the fenced claim lock through business changes and completion, not just response storage.
        CommandResult result;
        try {
            result=switch(operation) {
                case SUBMIT -> submit(id,claim.userId(),amount);
                case ACCEPT -> accept(id);
                case REJECT, WITHDRAW -> close(id,operation);
            };
        } catch (BusinessException exception) {
            // Only deliberate business conflicts are receipts; unexpected DB errors roll back.
            result=new CommandResult(exception.errorCode().status().value(),json.writeValueAsString(Map.of(
                    "code",exception.errorCode().code(),"detail",exception.getMessage())),null);
        }
        claims.complete(claim,result);
        return result;
    }
    private CommandResult submit(UUID id,UUID buyer,long amount) throws JsonProcessingException {
        var state=offers.share(id);
        eligible(state);
        var now=offers.now();
        var offer=new Offer(Ids.newId(),id,buyer,state.sellerId(),amount,"AUD",Offer.Status.OPEN,1,null,now,now);
        if (offers.insert(offer)==0) throw new BusinessException(ErrorCode.OFFER_ALREADY_OPEN,"An OPEN offer already exists for this listing.");
        return new CommandResult(201,json.writeValueAsString(offer),null);
    }
    private CommandResult accept(UUID id) throws JsonProcessingException {
        var initial=offers.find(id);
        var state=authority.lock(initial.listingId());
        eligible(state);
        var offer=offers.lock(id);
        if (offer.status()!=Offer.Status.OPEN) throw new BusinessException(ErrorCode.STATE_CONFLICT,"Only OPEN offers can be accepted.");
        var now=offers.now();
        UUID tradeId=Ids.newId();
        var trade=new TradeView(tradeId,offer.listingId(),id,offer.buyerId(),offer.sellerId(),offer.amountCents(),"AUD",
                "RESERVED",1,now.plus(reservationTtl),null,null,null,null,null,null,null,now,now);
        offers.reserve(state.listingId(),state.version(),tradeId,now);
        offers.trade(trade);
        offers.accept(id,tradeId,now);
        tradability.changed(authority.find(state.listingId()));
        String correlation=MDC.get(CorrelationIdFilter.MDC_KEY);
        if (correlation==null) correlation=UUID.randomUUID().toString();
        com.fasterxml.jackson.databind.node.ObjectNode snapshot=json.valueToTree(trade);
        snapshot.remove("id");
        snapshot.put("tradeId",tradeId.toString());
        UUID eventId=Ids.newId();
        snapshot.put("eventId",eventId.toString()).put("eventType","TradeReserved").put("schemaVersion",1)
                .put("aggregateType","Trade").put("occurredAt",now.toString()).put("correlationId",correlation);
        offers.enqueue(eventId,tradeId,"TradeReserved",json.writeValueAsString(snapshot),now,correlation,json.writeValueAsString(telemetry.capture()));
        eventId=Ids.newId();
        var expiry=Map.of("eventId",eventId,"eventType","TradeExpirationCheckRequested","schemaVersion",1,
                "aggregateType","Trade","tradeId",tradeId,"version",1,"dueAt",trade.paymentDueAt(),"occurredAt",now,"correlationId",correlation);
        offers.enqueue(eventId,tradeId,"TradeExpirationCheckRequested",json.writeValueAsString(expiry),now,correlation,json.writeValueAsString(telemetry.capture()));
        return new CommandResult(201,json.writeValueAsString(trade),"/api/v1/trades/"+tradeId);
    }
    private CommandResult close(UUID id,Operation operation) throws JsonProcessingException {
        var offer=offers.lock(id);
        var target=operation==Operation.REJECT ? Offer.Status.REJECTED : Offer.Status.WITHDRAWN;
        if (offer.status()!=target) {
            if (offer.status()!=Offer.Status.OPEN) throw new BusinessException(ErrorCode.STATE_CONFLICT,"Offer is no longer OPEN.");
            offers.close(id,target);
            offer=offers.find(id);
        }
        return new CommandResult(200,json.writeValueAsString(offer),null);
    }
    private void eligible(TradabilityState state) {
        if (state.status()==TradabilityState.Status.SOLD) throw new BusinessException(ErrorCode.LISTING_SOLD,"Listing has been sold.");
        if (state.status()!=TradabilityState.Status.ELIGIBLE) throw new BusinessException(ErrorCode.LISTING_LOCKED,"Listing is not eligible.");
    }
}
