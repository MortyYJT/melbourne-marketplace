package com.melbournemarketplace.app;

import com.melbournemarketplace.user.CancellationRisk;
import java.util.UUID;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
@EnableScheduling
@ConditionalOnProperty(name = "marketplace.risk.scan.enabled", havingValue = "true")
class RiskExpiryScan {
    private final CancellationRisk risk;
    private final RiskPeriods periods;

    RiskExpiryScan(CancellationRisk risk, RiskPeriods periods) {
        this.risk = risk;
        this.periods = periods;
    }

    @Scheduled(fixedDelayString = "${marketplace.risk.scan.interval:30s}")
    void reconcile() {
        for (var owner : risk.duePeriods()) {
            periods.reconcile(owner, UUID.randomUUID().toString());
        }
    }
}
