package com.melbournemarketplace.app;

import static org.apache.rocketmq.client.consumer.listener.ConsumeConcurrentlyStatus.CONSUME_SUCCESS;
import static org.apache.rocketmq.client.consumer.listener.ConsumeConcurrentlyStatus.RECONSUME_LATER;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.melbournemarketplace.common.EventEnvelope;
import com.melbournemarketplace.common.Inbox;
import java.util.List;
import org.apache.rocketmq.client.consumer.listener.ConsumeConcurrentlyContext;
import org.apache.rocketmq.client.consumer.listener.ConsumeConcurrentlyStatus;
import org.apache.rocketmq.client.consumer.listener.MessageListenerConcurrently;
import org.apache.rocketmq.common.message.MessageExt;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

@Service
final class ReservationExpiryInbox implements MessageListenerConcurrently {
    private static final Logger log = LoggerFactory.getLogger(ReservationExpiryInbox.class);
    private final TransactionTemplate transaction;
    private final ObjectMapper json;
    private final Inbox inbox;
    private final ReservationExpiry expiry;

    ReservationExpiryInbox(PlatformTransactionManager manager, ObjectMapper json, Inbox inbox, ReservationExpiry expiry) {
        transaction = new TransactionTemplate(manager);
        transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.json = json;
        this.inbox = inbox;
        this.expiry = expiry;
    }

    @Override
    public ConsumeConcurrentlyStatus consumeMessage(List<MessageExt> messages, ConsumeConcurrentlyContext context) {
        if (messages.size() != 1) return RECONSUME_LATER;
        var message = messages.getFirst();
        if (!"ReservationExpiryCheck".equals(message.getTags())) return RECONSUME_LATER;
        try {
            var check = EventEnvelope.reservationCheck(json, message.getKeys(), message.getBody());
            // The logical consumer stays the same across broker groups and application restarts.
            return transaction.execute(tx -> {
                inbox.limitLockWait();
                if (inbox.record("reservation-expiry-v1", check.eventId()) == 0) return CONSUME_SUCCESS;
                var outcome = expiry.check(check.listingId(), check.tradeId(), check.expectedVersion(),
                        check.deadline(), check.correlationId(), "MQ");
                if (outcome == ReservationExpiry.Outcome.EARLY) {
                    tx.setRollbackOnly();
                    return RECONSUME_LATER;
                }
                return CONSUME_SUCCESS;
            });
        } catch (RuntimeException failure) {
            // Includes failures raised by COMMIT. Never log the envelope or database exception text.
            log.warn("Reservation timer not acknowledged ({})", failure.getClass().getSimpleName());
            return RECONSUME_LATER;
        }
    }
}
