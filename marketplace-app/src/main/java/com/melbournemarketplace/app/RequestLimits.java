package com.melbournemarketplace.app;

import com.alibaba.csp.sentinel.Entry;
import com.alibaba.csp.sentinel.SphU;
import com.alibaba.csp.sentinel.slots.block.BlockException;
import com.alibaba.csp.sentinel.slots.block.RuleConstant;
import com.alibaba.csp.sentinel.slots.block.flow.FlowRule;
import com.alibaba.csp.sentinel.slots.block.flow.FlowRuleManager;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.List;
import java.util.Map;
import org.redisson.api.RScript;
import org.redisson.api.RedissonClient;
import org.redisson.client.RedisException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/** Nginx supplies the client address. Each replica also bounds concurrent work locally. */
@Component
@ConditionalOnProperty(name = "marketplace.limits.enabled", havingValue = "true")
@Order(Ordered.HIGHEST_PRECEDENCE + 10)
class RequestLimits extends OncePerRequestFilter {
    private static final String COUNT = """
            local n = redis.call('INCR', KEYS[1])
            if n == 1 then redis.call('EXPIRE', KEYS[1], 60) end
            return n
            """;
    private final RScript redis;
    private final ObjectMapper json;
    private final Map<String, Integer> budgets;

    RequestLimits(RedissonClient client, ObjectMapper json,
                  @Value("${marketplace.limits.read:600}") int read,
                  @Value("${marketplace.limits.auth:45}") int auth,
                  @Value("${marketplace.limits.upload:45}") int upload,
                  @Value("${marketplace.limits.write:180}") int write) {
        this.redis = client.getScript();
        this.json = json;
        budgets = Map.of("read", read, "auth", auth, "upload", upload, "write", write);
        FlowRuleManager.loadRules(List.of(limit("read", 32), limit("auth", 6),
                limit("upload", 4), limit("write", 12)));
    }

    private static FlowRule limit(String group, int concurrent) {
        return new FlowRule(group).setGrade(RuleConstant.FLOW_GRADE_THREAD).setCount(concurrent);
    }

    private String group(HttpServletRequest request) {
        String path = request.getRequestURI();
        if (path.startsWith("/api/v1/auth/")) return "auth";
        if (path.equals("/api/v1/photos")) return "upload";
        return request.getMethod().equals("GET") ? "read" : "write";
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String group = group(request);
        String key = "v1:limit:" + group + ":" + request.getRemoteAddr();
        try {
            long count = redis.eval(RScript.Mode.READ_WRITE, COUNT, RScript.ReturnType.INTEGER, List.of(key));
            if (count > budgets.get(group)) {
                reject(response, 429, "RATE_LIMITED");
                return;
            }
        } catch (RedisException unavailable) {
            // Read-only browsing can still run under local concurrency protection.
            if (!group.equals("read")) {
                reject(response, 503, "DEPENDENCY_UNAVAILABLE");
                return;
            }
        }
        Entry entry;
        try {
            entry = SphU.entry(group);
        } catch (BlockException busy) {
            reject(response, 429, "RATE_LIMITED");
            return;
        }
        try {
            chain.doFilter(request, response);
        } finally {
            entry.exit();
        }
    }

    private void reject(HttpServletResponse response, int status, String code) throws IOException {
        response.setStatus(status);
        response.setContentType("application/json");
        json.writeValue(response.getOutputStream(), Map.of("code", code, "message", "Please retry later.",
                "retryable", true, "correlationId", response.getHeader(CorrelationIdFilter.HEADER)));
    }
}
