package com.melbournemarketplace.common;

import java.util.Map;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.env.EnvironmentPostProcessor;
import org.springframework.core.Ordered;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.MapPropertySource;

/** Boot otherwise constructs an OTel batch processor even when observation tracing is off. */
public class TracingEnvironment implements EnvironmentPostProcessor, Ordered {
    @Override public int getOrder() { return Ordered.LOWEST_PRECEDENCE; }
    @Override public void postProcessEnvironment(ConfigurableEnvironment environment, SpringApplication application) {
        if (!environment.getProperty("management.tracing.enabled",Boolean.class,false)) {
            String existing=environment.getProperty("spring.autoconfigure.exclude","");
            String disabled="org.springframework.boot.actuate.autoconfigure.tracing.OpenTelemetryTracingAutoConfiguration";
            environment.getPropertySources().addFirst(new MapPropertySource("marketplaceTracingOff",
                    Map.of("spring.autoconfigure.exclude",existing.isBlank()?disabled:existing+","+disabled)));
        }
    }
}
