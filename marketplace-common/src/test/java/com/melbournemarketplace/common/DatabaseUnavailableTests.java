package com.melbournemarketplace.common;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import java.sql.SQLTransientConnectionException;
import org.junit.jupiter.api.Test;
import org.springframework.dao.QueryTimeoutException;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

@ExtendWith(OutputCaptureExtension.class)
class DatabaseUnavailableTests {
    @RestController
    static class PoolController {
        @GetMapping("/pool")
        String pool() {
            // Shape of Spring's CannotGetJdbcConnectionException around a Hikari acquire timeout.
            throw new IllegalStateException("Failed to obtain JDBC Connection",
                    new SQLTransientConnectionException("pool - Connection is not available, request timed out after 1000ms."));
        }
    }

    @RestController
    static class StatementController {
        @GetMapping("/statement")
        String statement() {
            // Shape of MyBatis/Spring's statement-timeout translation: a multi-line message.
            throw new QueryTimeoutException(
                    "\n### Error querying database.  Cause: timeout\n### SQL: SELECT id FROM listings WHERE id=?",
                    new java.sql.SQLException("ERROR: canceling statement due to statement timeout"));
        }
    }

    @Test
    void statementTimeoutIsLoggedOnOneLine(CapturedOutput output) throws Exception {
        MockMvcBuilders.standaloneSetup(new StatementController())
                .setControllerAdvice(new CommonExceptionHandler()).build()
                .perform(get("/statement"))
                .andExpect(status().isServiceUnavailable());
        assertThat(output).contains("Database unavailable (QueryTimeoutException): "
                + "ERROR: canceling statement due to statement timeout");
        assertThat(output).doesNotContain("### SQL");
    }

    @Test
    void poolAcquireTimeoutIs503WithRetryAfterAndNoStackTrace(CapturedOutput output) throws Exception {
        MockMvcBuilders.standaloneSetup(new PoolController())
                .setControllerAdvice(new CommonExceptionHandler()).build()
                .perform(get("/pool"))
                .andExpect(status().isServiceUnavailable())
                .andExpect(header().string("Retry-After", "1"))
                .andExpect(content().contentTypeCompatibleWith("application/problem+json"))
                .andExpect(jsonPath("$.code").value("UPSTREAM_UNAVAILABLE"));
        assertThat(output).contains("Database unavailable (SQLTransientConnectionException): pool - Connection is not available");
        assertThat(output).doesNotContain("\tat ");
    }
}
