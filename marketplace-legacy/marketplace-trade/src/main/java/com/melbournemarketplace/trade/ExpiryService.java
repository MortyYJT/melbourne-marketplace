package com.melbournemarketplace.trade;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.melbournemarketplace.common.BusinessException;
import com.melbournemarketplace.common.ErrorCode;
import java.time.Instant;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class ExpiryService {
    public record Trigger(UUID tradeId,long version,Instant dueAt) {}
    // The MQ caller can retry BUSY/NOT_DUE without committing an inbox marker.
    public enum Outcome { EXPIRED, UNCHANGED, NOT_DUE, BUSY }
    private final ExpiryMapper expiry;
    private final TradeMapper trades;
    private final TradeExecution transitions;
    private final ObjectMapper json;
    ExpiryService(ExpiryMapper expiry,TradeMapper trades,TradeExecution transitions,ObjectMapper json) {
        this.expiry=expiry;this.trades=trades;this.transitions=transitions;this.json=json;
    }
    // REQUIRED lets a future consumer's inbox participate in this same transaction.
    @Transactional(rollbackFor=JsonProcessingException.class)
    public Outcome expire(Trigger signal) throws JsonProcessingException {
        UUID listing=trades.listingId(signal.tradeId());
        if (listing==null) throw new BusinessException(ErrorCode.NOT_FOUND,"Expiry trade not found.");
        var authority=expiry.lockAuthority(listing);
        if (authority==null || expiry.lockTrade(signal.tradeId())==null) return Outcome.BUSY;
        var trade=json.readValue(trades.find(signal.tradeId()),TradeView.class);
        if (!trade.status().equals("RESERVED") || trade.version()!=signal.version() || !trade.paymentDueAt().equals(signal.dueAt()))
            return Outcome.UNCHANGED;
        Instant now=expiry.now();
        if (!now.isAfter(trade.paymentDueAt())) return Outcome.NOT_DUE;
        transitions.timeout(trade,authority,now);
        return Outcome.EXPIRED;
    }
}
