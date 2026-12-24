package com.melbournemarketplace.trade;

import com.melbournemarketplace.common.MessageTelemetry;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.export.SpanExporter;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.autoconfigure.actuate.observability.AutoConfigureObservability;
import org.springframework.context.ApplicationContext;
import static org.assertj.core.api.Assertions.*;

@SpringBootTest
@AutoConfigureObservability
class ServerObservabilityDefaultsTests extends TradeInfrastructureTest {
    @Autowired ApplicationContext context;
    @Autowired MessageTelemetry telemetry;
    @Test void defaultConfigurationDoesNotCreateTraceSdkOrExporters() {
        assertThat(context.getBeansOfType(SpanExporter.class)).isEmpty();
        assertThat(context.getBeansOfType(SdkTracerProvider.class)).isEmpty();
        assertThat(telemetry.capture()).isEmpty();
    }
}
