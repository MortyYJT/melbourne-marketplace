package com.melbournemarketplace.common;

import io.micrometer.tracing.Span;
import io.micrometer.tracing.Tracer;
import io.micrometer.tracing.propagation.Propagator;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;
import static org.assertj.core.api.Assertions.assertThat;

class MessageTelemetryTests {
    private final MessageTelemetry telemetry=new MessageTelemetry(Tracer.NOOP,Propagator.NOOP);

    @Test void legacyMessageWithoutCorrelationPropertyPreservesCurrentMdc() {
        MDC.put("correlationId","existing-correlation");
        try {
            try(var scope=telemetry.start("legacy expiry",Map.of(),null,Span.Kind.CONSUMER)) {
                assertThat(MDC.get("correlationId")).isEqualTo("existing-correlation");
            }
            assertThat(MDC.get("correlationId")).isEqualTo("existing-correlation");
        } finally {MDC.remove("correlationId");}
    }
    @Test void presentMessageCorrelationIsScopedAndRestoresCurrentMdc() {
        MDC.put("correlationId","existing-correlation");
        try {
            try(var scope=telemetry.start("new expiry",Map.of(),"message-correlation",Span.Kind.CONSUMER)) {
                assertThat(MDC.get("correlationId")).isEqualTo("message-correlation");
            }
            assertThat(MDC.get("correlationId")).isEqualTo("existing-correlation");
        } finally {MDC.remove("correlationId");}
    }
}
