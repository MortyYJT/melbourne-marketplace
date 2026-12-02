package com.melbournemarketplace.trade;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.melbournemarketplace.common.BusinessException;
import com.melbournemarketplace.common.ErrorCode;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import org.springframework.stereotype.Service;

@Service
class TradeService {
    record Page(List<TradeView> items,int page,int size,long totalElements) {}
    private final TradeMapper trades;
    private final OfferClaims claims;
    private final TradeExecution execution;
    private final ObjectMapper json;
    TradeService(TradeMapper trades,OfferClaims claims,TradeExecution execution,ObjectMapper json) {
        this.trades=trades;this.claims=claims;this.execution=execution;this.json=json;
    }
    TradeView get(UUID id,UUID user) throws JsonProcessingException {
        String stored=trades.find(id);
        if (stored==null) throw new BusinessException(ErrorCode.NOT_FOUND,"Trade not found.");
        var trade=json.readValue(stored,TradeView.class);
        if (!trade.buyerId().equals(user) && !trade.sellerId().equals(user))
            throw new BusinessException(ErrorCode.NOT_FOUND,"Trade not found.");
        return trade;
    }
    OfferExecution.Result execute(UUID id,UUID user,UUID key,TradeExecution.Operation operation) throws JsonProcessingException {
        var trade=get(id,user);
        if (operation==TradeExecution.Operation.PAY && !trade.buyerId().equals(user))
            throw new BusinessException(ErrorCode.FORBIDDEN,"Only the buyer can simulate payment.");
        String route="POST /api/v1/trades/{id}/"+operation.path;
        String hash;
        try {
            hash=HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(json.writeValueAsBytes(id)));
        } catch (NoSuchAlgorithmException exception) {throw new IllegalStateException("SHA-256 is required by the JDK",exception);}
        var claim=claims.claim(user,route,key,hash);
        return claim.status().equals("COMPLETED") ? new OfferExecution.Result(claim.responseStatus(),claim.responseBody(),claim.responseLocation())
                : execution.execute(claim,operation,id);
    }
    Page mine(UUID user,TradeQuery query) throws JsonProcessingException {
        var items=new ArrayList<TradeView>();
        for (String row:trades.list(user,query,query.page()*query.size())) items.add(json.readValue(row,TradeView.class));
        return new Page(items,query.page(),query.size(),trades.count(user,query));
    }
}
