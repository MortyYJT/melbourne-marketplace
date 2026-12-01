package com.melbournemarketplace.listing;

import com.melbournemarketplace.common.BusinessException;
import com.melbournemarketplace.common.ErrorCode;
import com.melbournemarketplace.common.Ids;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Service
class CreateIdempotency {
    private final IdempotencyMapper records;
    CreateIdempotency(IdempotencyMapper records) { this.records = records; }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public IdempotencyRecord claim(UUID owner, UUID key, String hash) {
        records.expireCompleted(owner, key);
        int inserted = records.insert(owner, key, Ids.newId(), hash, Ids.newId());
        var record = records.lock(owner, key);
        if (!record.requestHash().equals(hash)) {
            throw new BusinessException(ErrorCode.IDEMPOTENCY_KEY_REUSED, "Key was used for a different request.");
        }
        if (record.status().equals("COMPLETED") || inserted == 1) return record;
        if (record.leaseActive()) {
            throw new BusinessException(ErrorCode.REQUEST_IN_PROGRESS, "Request is being processed.");
        }
        records.reclaim(owner, key, Ids.newId());
        return records.lock(owner, key);
    }
}
