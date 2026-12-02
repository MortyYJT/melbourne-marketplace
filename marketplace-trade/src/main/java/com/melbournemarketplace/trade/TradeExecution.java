package com.melbournemarketplace.trade;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.melbournemarketplace.common.MessageTelemetry;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.melbournemarketplace.common.BusinessException;
import com.melbournemarketplace.common.CorrelationIdFilter;
import com.melbournemarketplace.common.ErrorCode;
import com.melbournemarketplace.common.Ids;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import org.slf4j.MDC;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
class TradeExecution {
    enum Operation {
        PAY("payment-simulation"), CONFIRM("confirm-handover"), CANCEL("cancel");
        final String path;
        Operation(String path) {this.path=path;}
    }
    private final TradeMapper trades;
    private final TradabilityMapper authority;
    private final TradabilityService tradability;
    private final ClaimMapper claims;
    private final ObjectMapper json;
    private final MessageTelemetry telemetry;
    TradeExecution(TradeMapper trades,TradabilityMapper authority,TradabilityService tradability,
                   ClaimMapper claims,ObjectMapper json,MessageTelemetry telemetry) {
        this.telemetry=telemetry; this.trades=trades;this.authority=authority;this.tradability=tradability;this.claims=claims;this.json=json;
    }
    @Transactional(rollbackFor=JsonProcessingException.class)
    public CommandResult execute(OfferClaim claim,Operation operation,UUID id) throws JsonProcessingException {
        var current=claims.lock(claim.userId(),claim.route(),claim.requestKey());
        if (!current.status().equals("IN_PROGRESS") || !current.claimToken().equals(claim.claimToken()) || !current.leaseActive())
            throw new BusinessException(ErrorCode.REQUEST_IN_PROGRESS,"Execution claim has expired; retry with the same key.");
        // Immutable listing ID is read first; every domain lock still starts with authority.
        var state=authority.lock(trades.listingId(id));
        trades.lock(id);
        var trade=snapshot(id);
        CommandResult result;
        try {
            String event=switch(operation) {
                case PAY -> pay(trade,state);
                case CONFIRM -> confirm(trade,state,claim.userId());
                case CANCEL -> cancel(trade,state,claim.userId());
            };
            trade=snapshot(id);
            if (event!=null) enqueue(trade,event);
            result=new CommandResult(200,json.writeValueAsString(trade),null);
        } catch (BusinessException exception) {
            result=new CommandResult(exception.errorCode().status().value(),json.writeValueAsString(Map.of(
                    "code",exception.errorCode().code(),"detail",exception.getMessage())),null);
        }
        claims.complete(claim,result);
        return result;
    }
    private String pay(TradeView trade,TradabilityState state) {
        if (trade.status().equals("PAID_SIMULATED")) return null;
        requireState(trade.status().equals("RESERVED"));
        requireOccupation(trade,state);
        Instant now=trades.now();
        if (now.isAfter(trade.paymentDueAt()))
            throw new BusinessException(ErrorCode.PAYMENT_DEADLINE_PASSED,"The payment deadline has passed.");
        trades.payment(trade,Ids.newId(),now);
        trades.pay(trade.id(),trade.version(),now);
        return "TradePaymentSimulated";
    }
    private String confirm(TradeView trade,TradabilityState state,UUID user) throws JsonProcessingException {
        if (trade.status().equals("COMPLETED")) return null;
        requireState(trade.status().equals("PAID_SIMULATED"));
        boolean buyer=trade.buyerId().equals(user);
        if ((buyer ? trade.buyerConfirmedAt() : trade.sellerConfirmedAt())!=null) return null;
        requireOccupation(trade,state);
        boolean complete=(buyer ? trade.sellerConfirmedAt() : trade.buyerConfirmedAt())!=null;
        Instant now=trades.now();
        trades.confirm(trade.id(),trade.version(),buyer,complete,now);
        if (complete) {
            finishAuthority(trade,state,"SOLD",now);
            trades.expireOffers(trade.listingId(),now);
        }
        return complete ? "TradeCompleted" : "TradeHandoverConfirmed";
    }
    private String cancel(TradeView trade,TradabilityState state,UUID user) throws JsonProcessingException {
        if (trade.status().equals("CANCELLED")) return null;
        requireState(trade.status().equals("RESERVED") || trade.status().equals("PAID_SIMULATED"));
        requireOccupation(trade,state);
        Instant now=trades.now();
        if (trade.status().equals("PAID_SIMULATED")) trades.refund(trade,Ids.newId(),now);
        String reason=trade.buyerId().equals(user) ? "BUYER_CANCELLED" : "SELLER_CANCELLED";
        trades.cancel(trade.id(),trade.version(),reason,now);
        finishAuthority(trade,state,"ELIGIBLE",now);
        return "TradeCancelled";
    }
    void timeout(TradeView trade,TradabilityState state,Instant now) throws JsonProcessingException {
        requireOccupation(trade,state);
        trades.cancel(trade.id(),trade.version(),"PAYMENT_TIMEOUT",now);
        finishAuthority(trade,state,"ELIGIBLE",now);
        enqueue(snapshot(trade.id()),"TradeCancelled");
    }
    private void requireState(boolean legal) {
        if (!legal) throw new BusinessException(ErrorCode.STATE_CONFLICT,"Operation is not allowed in this trade state.");
    }
    private void requireOccupation(TradeView trade,TradabilityState state) {
        if (state.status()!=TradabilityState.Status.RESERVED || !trade.id().equals(state.activeTradeId()))
            throw new IllegalStateException("Active trade does not match the reserved listing authority.");
    }
    private void finishAuthority(TradeView trade,TradabilityState state,String status,Instant now) throws JsonProcessingException {
        if (trades.finishAuthority(state,trade.id(),status,now)!=1)
            throw new IllegalStateException("Trade authority transition lost its occupation/version guard.");
        tradability.changed(authority.find(trade.listingId()));
    }
    private TradeView snapshot(UUID id) throws JsonProcessingException {
        return json.readValue(trades.find(id),TradeView.class);
    }
    private void enqueue(TradeView trade,String type) throws JsonProcessingException {
        UUID event=Ids.newId();
        String correlation=MDC.get(CorrelationIdFilter.MDC_KEY);
        if (correlation==null) correlation=UUID.randomUUID().toString();
        ObjectNode snapshot=json.valueToTree(trade);
        snapshot.remove("id");
        snapshot.put("tradeId",trade.id().toString()).put("eventId",event.toString()).put("eventType",type)
                .put("aggregateType","Trade").put("schemaVersion",1).put("occurredAt",trade.updatedAt().toString())
                .put("correlationId",correlation);
        trades.enqueue(event,trade,type,json.writeValueAsString(snapshot),correlation,json.writeValueAsString(telemetry.capture()));
    }
}
