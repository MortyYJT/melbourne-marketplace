package com.melbournemarketplace.trade;

import java.util.UUID;

record OutboxEvent(UUID eventId, String eventType, String payload, int attempts, String traceContext, String correlationId) {}
