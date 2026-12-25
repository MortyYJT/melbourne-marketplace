package com.melbournemarketplace.app;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnProperty(name = "marketplace.outbox.publisher.enabled", havingValue = "true")
final class OutboxPublisher {}
