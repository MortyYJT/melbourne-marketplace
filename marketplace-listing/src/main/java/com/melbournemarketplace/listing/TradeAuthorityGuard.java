package com.melbournemarketplace.listing;

import com.alibaba.csp.sentinel.*;
import com.alibaba.csp.sentinel.slots.block.*;
import com.alibaba.csp.sentinel.slots.block.degrade.*;
import com.alibaba.csp.sentinel.slots.block.flow.*;

import io.micrometer.core.instrument.MeterRegistry;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClientException;

import java.util.List;
import java.util.function.Supplier;

@Component
class TradeAuthorityGuard {
    static final String RESOURCE = "listing.trade.authority";
    private final boolean enabled;
    private final MeterRegistry meters;

    TradeAuthorityGuard(
            @Value("${marketplace.governance.enabled:false}") boolean enabled,
            @Value("${marketplace.governance.authority-concurrency:8}") int concurrency,
            @Value("${marketplace.governance.breaker-min-requests:5}") int minimum,
            @Value("${marketplace.governance.breaker-slow-ms:1000}") int slowMs,
            MeterRegistry meters) {
        this.enabled = enabled;
        this.meters = meters;
        if (enabled) {
            FlowRuleManager.loadRules(
                    List.of(
                            new FlowRule(RESOURCE)
                                    .setGrade(RuleConstant.FLOW_GRADE_THREAD)
                                    .setCount(concurrency)));
            // Sentinel compares ratios with >; the previous double includes exactly 50%.
            DegradeRuleManager.loadRules(
                    List.of(
                            new DegradeRule(RESOURCE)
                                    .setGrade(RuleConstant.DEGRADE_GRADE_EXCEPTION_RATIO)
                                    .setCount(Math.nextDown(.5))
                                    .setMinRequestAmount(minimum)
                                    .setStatIntervalMs(10000)
                                    .setTimeWindow(5),
                            new DegradeRule(RESOURCE)
                                    .setGrade(RuleConstant.DEGRADE_GRADE_RT)
                                    .setCount(slowMs)
                                    .setSlowRatioThreshold(Math.nextDown(.5))
                                    .setMinRequestAmount(minimum)
                                    .setStatIntervalMs(10000)
                                    .setTimeWindow(5)));
        }
    }

    ResponseEntity<String> call(Supplier<ResponseEntity<String>> request) {
        if (!enabled) return request.get();
        try (var entry = SphU.entry(RESOURCE)) {
            try {
                var result = request.get();
                if (result.getStatusCode().is5xxServerError())
                    Tracer.traceEntry(
                            new IllegalStateException("Trade authority unavailable"), entry);
                return result;
            } catch (RestClientException exception) {
                Tracer.traceEntry(exception, entry);
                throw exception;
            }
        } catch (BlockException exception) {
            meters.counter("marketplace.authority.rejected").increment();
            return ResponseEntity.status(503).body("");
        }
    }
}
