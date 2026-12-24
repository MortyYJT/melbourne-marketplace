package com.melbournemarketplace.common;

import io.micrometer.tracing.Span;
import io.micrometer.tracing.Tracer;
import io.micrometer.tracing.propagation.Propagator;
import java.util.HashMap;
import java.util.Map;
import org.slf4j.MDC;

/** W3C transport context is metadata, separate from the versioned business payload. */
public class MessageTelemetry {
    private final Tracer tracer;
    private final Propagator propagator;
    public MessageTelemetry(Tracer tracer, Propagator propagator) { this.tracer=tracer; this.propagator=propagator; }
    public Map<String,String> capture() {
        Map<String,String> carrier=new HashMap<>();
        if (tracer.currentSpan()!=null) propagator.inject(tracer.currentSpan().context(),carrier,Map::put);
        return carrier;
    }
    public Scope start(String name, Map<String,String> carrier, String correlation, Span.Kind kind) {
        var span=propagator.extract(carrier,Map::get).name(name).kind(kind).start();
        return new Scope(span,tracer.withSpan(span),correlation);
    }
    public static final class Scope implements AutoCloseable {
        private final Span span;
        private final Tracer.SpanInScope scope;
        private final String previous;
        Scope(Span span,Tracer.SpanInScope scope,String correlation) {
            this.span=span; this.scope=scope; this.previous=MDC.get(CorrelationIdFilter.MDC_KEY);
            if (correlation!=null) MDC.put(CorrelationIdFilter.MDC_KEY,correlation);
        }
        public void error(Throwable error) { span.error(error); }
        @Override public void close() {
            scope.close(); span.end();
            if (previous==null) MDC.remove(CorrelationIdFilter.MDC_KEY);
            else MDC.put(CorrelationIdFilter.MDC_KEY,previous);
        }
    }
}
