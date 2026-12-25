package com.melbournemarketplace.common;

import java.net.URI;
import org.slf4j.MDC;
import org.springframework.http.ProblemDetail;

public final class Problems {
    private Problems() {}

    public static ProblemDetail create(ErrorCode code, String detail, String path) {
        return create(code, detail, path, MDC.get(CorrelationIdFilter.MDC_KEY));
    }

    public static ProblemDetail create(ErrorCode code, String detail, String path, String correlationId) {
        var problem = ProblemDetail.forStatusAndDetail(code.status(), detail);
        problem.setInstance(URI.create(path));
        problem.setProperty("code", code.code());
        problem.setProperty("correlationId", correlationId);
        return problem;
    }
}
