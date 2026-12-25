package com.melbournemarketplace.common;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.boot.test.context.runner.ReactiveWebApplicationContextRunner;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.util.HashSet;

import static org.assertj.core.api.Assertions.*;

class CommonComponentsTests {
    @Test
    void idsAreUniqueVersionSevenWithCurrentTimestamp() {
        var ids = new HashSet<java.util.UUID>();
        long before = System.currentTimeMillis();
        for (int i = 0; i < 1000; i++) {
            var id = Ids.newId();
            assertThat(id.version()).isEqualTo(7);
            assertThat(id.variant()).isEqualTo(2);
            assertThat(id.getMostSignificantBits() >>> 16).isBetween(before, System.currentTimeMillis());
            ids.add(id);
        }
        assertThat(ids).hasSize(1000);
    }

    @Test
    void correlationMdcIsRemovedEvenWhenChainThrows() {
        var filter = new CorrelationIdFilter();
        var request = new MockHttpServletRequest();
        request.addHeader("X-Correlation-Id", "failure-42");
        var response = new MockHttpServletResponse();
        assertThatThrownBy(() -> filter.doFilter(request, response, (req, res) -> {
            assertThat(MDC.get("correlationId")).isEqualTo("failure-42");
            throw new jakarta.servlet.ServletException("failure");
        })).isInstanceOf(jakarta.servlet.ServletException.class);
        assertThat(response.getHeader("X-Correlation-Id")).isEqualTo("failure-42");
        assertThat(MDC.get("correlationId")).isNull();
    }

    @Test
    void missingOrEmptyConfiguredTokenRejectsEverything() throws Exception {
        for (String configured : new String[]{null, ""}) {
            var filter = new InternalTokenFilter(configured, new ObjectMapper());
            var request = new MockHttpServletRequest("GET", "/internal/probe");
            request.addHeader("X-Internal-Token", "");
            var response = new MockHttpServletResponse();
            filter.doFilter(request, response, (req, res) -> fail("Must reject"));
            assertThat(response.getStatus()).isEqualTo(401);
            assertThat(response.getContentAsString()).contains("UNAUTHENTICATED");
        }
    }

    @Test
    void internalRootAndContextPathAreProtectedButPublicPathsAreNot() throws Exception {
        var filter = new InternalTokenFilter("secret", new ObjectMapper());
        for (String path : new String[]{"/app/internal", "/app/internal/nested"}) {
            var request = new MockHttpServletRequest("GET", path);
            request.setContextPath("/app");
            var response = new MockHttpServletResponse();
            filter.doFilter(request, response, (req, res) -> fail("Must reject"));
            assertThat(response.getStatus()).isEqualTo(401);
        }
        var request = new MockHttpServletRequest("GET", "/internal-public");
        var response = new MockHttpServletResponse();
        filter.doFilter(request, response, (req, res) -> res.getWriter().write("public"));
        assertThat(response.getContentAsString()).isEqualTo("public");
    }

    @Test
    void autoConfigurationOnlyActivatesForServletApplications() {
        var config = AutoConfigurations.of(CommonAutoConfiguration.class);
        new ApplicationContextRunner().withConfiguration(config).run(context ->
                assertThat(context).doesNotHaveBean(CommonExceptionHandler.class));
        new ReactiveWebApplicationContextRunner().withConfiguration(config).run(context ->
                assertThat(context).doesNotHaveBean(CommonExceptionHandler.class));
        new WebApplicationContextRunner().withConfiguration(config)
                .withBean(ObjectMapper.class, ObjectMapper::new)
                .run(context -> {
                    assertThat(context).hasSingleBean(CommonExceptionHandler.class);
                    assertThat(context).hasBean("correlationIdFilter");
                    assertThat(context).hasBean("internalTokenFilter");
                });
    }
}
