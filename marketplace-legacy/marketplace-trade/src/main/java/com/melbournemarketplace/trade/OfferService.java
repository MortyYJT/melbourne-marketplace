package com.melbournemarketplace.trade;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.melbournemarketplace.common.BusinessException;
import com.melbournemarketplace.common.ErrorCode;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import org.springframework.stereotype.Service;

@Service
class OfferService {
    record Page(List<Offer> items,int page,int size,long totalElements) {}
    record Input(UUID targetId,Long amountCents) {}
    private final OfferMapper offers;
    private final TradabilityService authority;
    private final Claims claims;
    private final OfferExecution execution;
    private final ObjectMapper json;
    private final OfferHotKeys hotKeys;
    OfferService(OfferMapper offers,TradabilityService authority,Claims claims,OfferExecution execution,ObjectMapper json,OfferHotKeys hotKeys) {
        this.offers=offers;this.authority=authority;this.claims=claims;this.execution=execution;this.json=json;this.hotKeys=hotKeys;
    }
    CommandResult execute(UUID id,UUID user,UUID key,OfferExecution.Operation operation,Long amount) throws JsonProcessingException {
        // Immutable ownership is checked before keyed replay, current state only after replay.
        if (operation==OfferExecution.Operation.SUBMIT) {
            hotKeys.check(id);
            if (authority.get(id).sellerId().equals(user)) throw new BusinessException(ErrorCode.FORBIDDEN,"Cannot offer on your own listing.");
        } else {
            var offer=offers.find(id);
            if (offer==null || (!offer.buyerId().equals(user) && !offer.sellerId().equals(user)))
                throw new BusinessException(ErrorCode.NOT_FOUND,"Offer not found.");
            boolean buyer=operation==OfferExecution.Operation.WITHDRAW;
            if (!(buyer ? offer.buyerId() : offer.sellerId()).equals(user))
                throw new BusinessException(ErrorCode.FORBIDDEN,"This operation requires the other participant's role.");
        }
        String route=operation==OfferExecution.Operation.SUBMIT ? "POST /api/v1/listings/{id}/offers"
                : "POST /api/v1/offers/{id}/"+operation.name().toLowerCase(java.util.Locale.ROOT);
        String hash;
        try {
            hash=HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(json.writeValueAsBytes(new Input(id,amount))));
        } catch(NoSuchAlgorithmException exception) { throw new IllegalStateException("SHA-256 is required by the JDK",exception); }
        var claim=claims.claim(user,route,key,hash);
        return claim.status().equals("COMPLETED") ? new CommandResult(claim.responseStatus(),claim.responseBody(),claim.responseLocation())
                : execution.execute(claim,operation,id,amount);
    }
    Page mine(UUID user,OfferQuery query) {
        return new Page(offers.list(user,query,query.page()*query.size()),query.page(),query.size(),offers.count(user,query));
    }
}
