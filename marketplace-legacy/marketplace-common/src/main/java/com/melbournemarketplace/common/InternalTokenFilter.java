package com.melbournemarketplace.common;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.MediaType;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.util.UrlPathHelper;
import org.springframework.util.StringUtils;
import org.springframework.http.server.PathContainer;
import org.springframework.web.util.pattern.PathPattern;
import org.springframework.web.util.pattern.PathPatternParser;

public class InternalTokenFilter extends OncePerRequestFilter {
    private static final PathPattern INTERNAL_PATH =
            PathPatternParser.defaultInstance.parse("/internal/**");
    private final byte[] expectedToken;
    private final ObjectMapper objectMapper;

    public InternalTokenFilter(String internalToken, ObjectMapper objectMapper) {
        this.expectedToken = internalToken == null ? new byte[0]
                : internalToken.getBytes(StandardCharsets.UTF_8);
        this.objectMapper = objectMapper;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        // Decode and strip matrix parameters like MVC, then collapse dot segments before matching.
        String path = StringUtils.cleanPath(UrlPathHelper.defaultInstance.getLookupPathForRequest(request));
        return !INTERNAL_PATH.matches(PathContainer.parsePath(path));
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                                  FilterChain chain) throws ServletException, IOException {
        String suppliedToken = request.getHeader("X-Internal-Token");
        if (expectedToken.length > 0 && suppliedToken != null
                && MessageDigest.isEqual(expectedToken, suppliedToken.getBytes(StandardCharsets.UTF_8))) {
            chain.doFilter(request, response);
            return;
        }
        var problem = Problems.create(ErrorCode.UNAUTHENTICATED,
                "A valid internal token is required.", request.getRequestURI());
        response.setStatus(problem.getStatus());
        response.setContentType(MediaType.APPLICATION_PROBLEM_JSON_VALUE);
        objectMapper.writeValue(response.getOutputStream(), problem);
    }
}
