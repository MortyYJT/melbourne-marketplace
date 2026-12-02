package com.melbournemarketplace.gateway;

import com.alibaba.csp.sentinel.SphU;
import com.alibaba.csp.sentinel.slots.block.BlockException;
import com.alibaba.csp.sentinel.slots.block.RuleConstant;
import com.alibaba.csp.sentinel.slots.block.flow.FlowRule;
import com.alibaba.csp.sentinel.slots.block.flow.FlowRuleManager;

import java.util.List;

// Run in a fresh JVM: Sentinel reads logging properties during static initialization.
public class SentinelLoggingProbe {
    public static void main(String[] args) throws InterruptedException {
        FlowRuleManager.loadRules(
                List.of(
                        new FlowRule("logging-probe")
                                .setGrade(RuleConstant.FLOW_GRADE_QPS)
                                .setCount(0)));
        int blocked = 0;
        for (int i = 0; i < 100; i++) {
            try (var entry = SphU.entry("logging-probe")) {
            } catch (BlockException exception) {
                blocked++;
            }
        }
        System.out.println("blocked=" + blocked);
        Thread.sleep(3200);
    }
}
