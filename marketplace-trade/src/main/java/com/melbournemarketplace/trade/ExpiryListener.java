package com.melbournemarketplace.trade;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.util.List;
import org.apache.rocketmq.client.consumer.listener.ConsumeConcurrentlyContext;
import org.apache.rocketmq.client.consumer.listener.ConsumeConcurrentlyStatus;
import org.apache.rocketmq.client.consumer.listener.MessageListenerConcurrently;
import org.apache.rocketmq.common.message.MessageExt;
import org.slf4j.LoggerFactory;

class ExpiryListener implements MessageListenerConcurrently {
    private final ExpiryInbox inbox;
    private final ObjectMapper json;
    ExpiryListener(ExpiryInbox inbox,ObjectMapper json) {this.inbox=inbox;this.json=json;}
    @Override
    public ConsumeConcurrentlyStatus consumeMessage(List<MessageExt> messages,ConsumeConcurrentlyContext context) {
        try {
            for (var message:messages) inbox.accept(json.readValue(message.getBody(),ExpiryEvent.class));
            return ConsumeConcurrentlyStatus.CONSUME_SUCCESS;
        } catch (ExpiryInbox.RetryLater exception) {
            LoggerFactory.getLogger(ExpiryListener.class).info(exception.getMessage());
            return ConsumeConcurrentlyStatus.RECONSUME_LATER;
        } catch (IOException | RuntimeException exception) {
            LoggerFactory.getLogger(ExpiryListener.class).error("Expiry delivery failed; broker will retry",exception);
            return ConsumeConcurrentlyStatus.RECONSUME_LATER;
        }
    }
}
