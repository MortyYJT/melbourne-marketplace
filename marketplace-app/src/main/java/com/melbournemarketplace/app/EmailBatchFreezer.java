package com.melbournemarketplace.app;

import com.melbournemarketplace.common.Ids;
import com.melbournemarketplace.notification.EmailBatches;
import java.util.List;
import java.util.UUID;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

@Service
public class EmailBatchFreezer {
    private final TransactionTemplate transaction;
    private final EmailBatches batches;

    EmailBatchFreezer(PlatformTransactionManager manager, EmailBatches batches) {
        this.transaction = new TransactionTemplate(manager);
        transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.batches = batches;
    }

    /** Returns a committed key, or null for an ineligible or busy starting row. This does not claim delivery. */
    public String freeze(UUID notification) {
        try {
            return transaction.execute(tx -> {
                batches.assign(notification, "batch:" + Ids.newId());
                return batches.key(notification);
            });
        } catch (CannotAcquireLockException busy) {
            return null;
        }
    }

    /** Retries address every member by the original key, regardless of subsequent delivery state. */
    public List<UUID> members(String key) {
        return batches.members(key);
    }
}
