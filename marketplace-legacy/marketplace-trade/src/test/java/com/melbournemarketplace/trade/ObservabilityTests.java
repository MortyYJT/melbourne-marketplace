package com.melbournemarketplace.trade;

import com.melbournemarketplace.common.MessageTelemetry;
import io.micrometer.tracing.Tracer;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.actuate.observability.AutoConfigureObservability;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.test.web.servlet.MockMvc;
import static org.assertj.core.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest(properties={"management.tracing.enabled=true","management.tracing.sampling.probability=1","management.otlp.tracing.export.enabled=false"})
@AutoConfigureObservability
@AutoConfigureMockMvc
class ObservabilityTests extends TradeInfrastructureTest {
    @Autowired Tracer tracer;
    @Autowired MessageTelemetry messages;
    @Autowired MockMvc mvc;
    @Autowired TradabilityService authority;
    @Autowired org.springframework.jdbc.core.JdbcTemplate jdbc;

    @Test void messageScopeContinuesTraceAndRestoresCorrelation() {
        var parent=tracer.nextSpan().name("test-request").start();
        Map<String,String> carrier;
        try(var scope=tracer.withSpan(parent)) {carrier=messages.capture();}
        try(var scope=messages.start("mq-consume",carrier,"message-42",io.micrometer.tracing.Span.Kind.CONSUMER)) {
            assertThat(tracer.currentSpan().context().traceId()).isEqualTo(parent.context().traceId());
            assertThat(org.slf4j.MDC.get("correlationId")).isEqualTo("message-42");
        } finally {parent.end();}
        assertThat(tracer.currentSpan()).isNull();
        assertThat(org.slf4j.MDC.get("correlationId")).isNull();
    }
    @Test void prometheusHasJvmDatabaseHttpAndOutboxMetrics() throws Exception {
        mvc.perform(get("/actuator/health")).andExpect(status().isOk());
        var response=mvc.perform(get("/actuator/prometheus")).andExpect(status().isOk()).andReturn();
        assertThat(response.getResponse().getContentAsString()).contains("jvm_memory_used_bytes","hikaricp_connections", "http_server_requests_seconds", "marketplace_outbox_pending", "marketplace_outbox_failed");
    }
    @Test void businessTransactionPersistsRequestContextWithOutbox() throws Exception {
        var parent=tracer.nextSpan().name("publication-request").start();
        var id=com.melbournemarketplace.common.Ids.newId();
        try(var scope=tracer.withSpan(parent)) {
            authority.command(id,java.util.UUID.randomUUID(),new EligibilityCommand(com.melbournemarketplace.common.Ids.newId(),true,0L));
        } finally {parent.end();}
        assertThat(jdbc.queryForObject("SELECT trace_context->>'traceparent' FROM outbox WHERE aggregate_id=?",String.class,id)).contains(parent.context().traceId());
    }
}
