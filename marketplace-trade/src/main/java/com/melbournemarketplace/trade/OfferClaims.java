package com.melbournemarketplace.trade;

import com.melbournemarketplace.common.BusinessException;
import com.melbournemarketplace.common.ErrorCode;
import com.melbournemarketplace.common.Ids;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
class OfferClaims {
    private final OfferClaimMapper database;
    OfferClaims(OfferClaimMapper database) { this.database=database; }
    @Transactional
    public OfferClaim claim(UUID user,String route,UUID key,String hash) {
        database.expire(user,route,key);
        boolean inserted=database.insert(user,route,key,hash,Ids.newId())==1;
        var row=database.lock(user,route,key);
        if (!row.requestHash().equals(hash)) throw new BusinessException(ErrorCode.IDEMPOTENCY_KEY_REUSED,"Key was used for different input or target.");
        if (row.status().equals("COMPLETED") || inserted) return row;
        if (row.leaseActive()) throw new BusinessException(ErrorCode.REQUEST_IN_PROGRESS,"Request is being processed.");
        database.reclaim(row,Ids.newId());
        return database.lock(user,route,key);
    }
}
