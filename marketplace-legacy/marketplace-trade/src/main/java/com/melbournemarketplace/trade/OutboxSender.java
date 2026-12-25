package com.melbournemarketplace.trade;

@FunctionalInterface
interface OutboxSender {
    void send(OutboxEvent event) throws Exception;
}
