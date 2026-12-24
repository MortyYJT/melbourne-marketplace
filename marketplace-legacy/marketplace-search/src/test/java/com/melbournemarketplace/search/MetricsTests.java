package com.melbournemarketplace.search;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.web.servlet.MockMvc;

@org.springframework.boot.test.autoconfigure.actuate.observability.AutoConfigureObservability
@SpringBootTest
@AutoConfigureMockMvc
class MetricsTests {
    @Autowired MockMvc mvc;
    @Autowired org.springframework.context.ApplicationContext context;

    @Test
    void prometheusIsAvailablePrivately() throws Exception {
        mvc.perform(get("/actuator/prometheus"))
                .andExpect(status().isOk())
                .andExpect(
                        content()
                                .string(
                                        org.hamcrest.Matchers.containsString(
                                                "jvm_memory_used_bytes")));
    }

    @Test
    void tracingIsOffByDefault() {
        org.assertj.core.api.Assertions.assertThat(
                        context.getBeansOfType(io.opentelemetry.sdk.trace.SdkTracerProvider.class))
                .isEmpty();
        org.assertj.core.api.Assertions.assertThat(
                        context.getBeansOfType(
                                io.opentelemetry.sdk.trace.export.SpanExporter.class))
                .isEmpty();
        org.assertj.core.api.Assertions.assertThat(
                        context.getEnvironment()
                                .getProperty("management.tracing.enabled", Boolean.class))
                .isFalse();
        org.assertj.core.api.Assertions.assertThat(
                        context.getEnvironment()
                                .getProperty(
                                        "management.otlp.tracing.export.enabled", Boolean.class))
                .isFalse();
    }
}
