package com.melbournemarketplace.common;

import io.micrometer.context.ContextRegistry;
import io.micrometer.tracing.Tracer;
import io.micrometer.tracing.propagation.Propagator;
import org.slf4j.MDC;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.context.annotation.Bean;

@AutoConfiguration(afterName="org.springframework.boot.actuate.autoconfigure.tracing.MicrometerTracingAutoConfiguration")
public class ObservabilityAutoConfiguration {
    @Bean MessageTelemetry messageTelemetry(ObjectProvider<Tracer> tracer,ObjectProvider<Propagator> propagator) {
        // Gateway already carries this key in Reactor Context. Restore it only for each signal's scope.
        ContextRegistry.getInstance().registerThreadLocalAccessor("correlationId",()->MDC.get("correlationId"),
                value->MDC.put("correlationId",value),()->MDC.remove("correlationId"));
        return new MessageTelemetry(tracer.getIfAvailable(()->Tracer.NOOP),propagator.getIfAvailable(()->Propagator.NOOP));
    }
}
