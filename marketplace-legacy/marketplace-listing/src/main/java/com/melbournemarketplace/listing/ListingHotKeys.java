package com.melbournemarketplace.listing;

import com.alibaba.csp.sentinel.EntryType;
import com.alibaba.csp.sentinel.SphU;
import com.alibaba.csp.sentinel.slots.block.BlockException;
import com.alibaba.csp.sentinel.slots.block.flow.param.*;
import com.melbournemarketplace.common.*;

import io.micrometer.core.instrument.MeterRegistry;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.UUID;

@Component
class ListingHotKeys {
    static final String RESOURCE = "listing.public.detail";
    private final boolean enabled;
    private final MeterRegistry meters;

    ListingHotKeys(
            @Value("${marketplace.governance.enabled:false}") boolean enabled,
            @Value("${marketplace.governance.hot-reads:40}") int threshold,
            MeterRegistry meters) {
        this.enabled = enabled;
        this.meters = meters;
        if (enabled)
            ParamFlowRuleManager.loadRules(
                    List.of(new ParamFlowRule(RESOURCE).setParamIdx(0).setCount(threshold)));
    }

    void check(UUID id) {
        if (!enabled) return;
        String key = id.toString();
        try {
            var entry = SphU.entry(RESOURCE, EntryType.IN, 1, key);
            entry.exit(1, key);
        } catch (BlockException exception) {
            meters.counter("marketplace.hot_key.rejected", "resource", "listing-detail")
                    .increment();
            throw new BusinessException(
                    ErrorCode.RATE_LIMITED, "Listing is receiving too many reads; retry shortly.");
        }
    }
}
