package com.melbournemarketplace.user;

import com.melbournemarketplace.commontest.CommonWebTestApplication;

import com.melbournemarketplace.common.BusinessException;
import com.melbournemarketplace.common.ErrorCode;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Min;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.web.bind.annotation.*;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest(classes = CommonWebTestApplication.class, properties = "marketplace.internal-token=test-secret")
@AutoConfigureMockMvc
@Import(CommonWebTests.ProbeController.class)
class CommonWebTests {
    @Autowired MockMvc mvc;

    @Test
    void businessErrorRoundTripsCorrelationId() throws Exception {
        mvc.perform(get("/probe/business").header("X-Correlation-Id", "request-42"))
                .andExpect(status().isConflict())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(header().string("X-Correlation-Id", "request-42"))
                .andExpect(jsonPath("$.type").value("about:blank"))
                .andExpect(jsonPath("$.title").value("Conflict"))
                .andExpect(jsonPath("$.status").value(409))
                .andExpect(jsonPath("$.detail").value("Already reserved"))
                .andExpect(jsonPath("$.instance").value("/probe/business"))
                .andExpect(jsonPath("$.code").value("STATE_CONFLICT"))
                .andExpect(jsonPath("$.correlationId").value("request-42"));
        assertThat(MDC.get("correlationId")).isNull();
    }

    @Test
    void validationErrorIncludesFieldErrors() throws Exception {
        mvc.perform(post("/probe/validate").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"))
                .andExpect(jsonPath("$.fieldErrors[0].field").value("name"))
                .andExpect(jsonPath("$.fieldErrors[0].message").isNotEmpty())
                .andExpect(jsonPath("$.fieldErrors[0].rejectedValue").doesNotExist());
    }

    @Test
    void unexpectedErrorHidesExceptionDetails() throws Exception {
        mvc.perform(get("/probe/unexpected"))
                .andExpect(status().isInternalServerError())
                .andExpect(jsonPath("$.code").value("INTERNAL_ERROR"))
                .andExpect(jsonPath("$.detail").value("An unexpected error occurred."))
                .andExpect(jsonPath("$.trace").doesNotExist())
                .andExpect(content().string(org.hamcrest.Matchers.not(containsString("secret"))));
    }

    @Test
    void absentCorrelationIdIsGeneratedAndVisibleInMdc() throws Exception {
        var result = mvc.perform(get("/probe/mdc"))
                .andExpect(status().isOk()).andReturn();
        String id = result.getResponse().getHeader("X-Correlation-Id");
        assertThat(UUID.fromString(id).version()).isEqualTo(4);
        assertThat(result.getResponse().getContentAsString()).isEqualTo(id);
        assertThat(MDC.get("correlationId")).isNull();
    }

    @Test
    void internalEndpointRejectsMissingAndWrongTokens() throws Exception {
        for (String token : new String[]{"", "wrong"}) {
            mvc.perform(get("/internal/probe").header("X-Internal-Token", token)
                            .header("X-Correlation-Id", "internal-42"))
                    .andExpect(status().isUnauthorized())
                    .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                    .andExpect(jsonPath("$.code").value("UNAUTHENTICATED"))
                    .andExpect(jsonPath("$.status").value(401))
                    .andExpect(jsonPath("$.correlationId").value("internal-42"))
                    .andExpect(header().string("X-Correlation-Id", "internal-42"));
        }
        mvc.perform(get("/internal/probe")).andExpect(status().isUnauthorized());
    }

    @Test
    void internalEndpointAcceptsCorrectToken() throws Exception {
        mvc.perform(get("/internal/probe").header("X-Internal-Token", "test-secret"))
                .andExpect(status().isOk()).andExpect(content().string("ok"));
    }

    @Test
    void requestParameterValidationIncludesFieldErrors() throws Exception {
        mvc.perform(get("/probe/quantity").param("quantity", "0"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"))
                .andExpect(jsonPath("$.fieldErrors[0].field").value("quantity"))
                .andExpect(jsonPath("$.fieldErrors[0].message").isNotEmpty());
    }

    @Test
    void malformedBodyAndMissingRouteUseProblemContract() throws Exception {
        mvc.perform(post("/probe/validate").contentType(MediaType.APPLICATION_JSON).content("{"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"));
        mvc.perform(get("/missing-route"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("NOT_FOUND"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "bad id", "line\nbreak", "日本語", "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"})
    void unsafeCorrelationIdsAreReplaced(String supplied) throws Exception {
        var result = mvc.perform(get("/probe/mdc").header("X-Correlation-Id", supplied))
                .andExpect(status().isOk()).andReturn();
        String id = result.getResponse().getHeader("X-Correlation-Id");
        assertThat(UUID.fromString(id).version()).isEqualTo(4);
        assertThat(result.getResponse().getContentAsString()).isEqualTo(id);
        assertThat(MDC.get("correlationId")).isNull();
    }

    @Test
    void maximumLengthSafeCorrelationIdIsPreserved() throws Exception {
        String id = "Ab_." + "-".repeat(60);
        mvc.perform(get("/probe/mdc").header("X-Correlation-Id", id))
                .andExpect(header().string("X-Correlation-Id", id))
                .andExpect(content().string(id));
    }

    @Test
    void wrongMethodUsesSafeProblemContract() throws Exception {
        assertFrameworkProblem(post("/probe/mdc"), 405, "METHOD_NOT_ALLOWED");
    }

    @Test
    void uuidTypeMismatchDoesNotEchoRejectedValue() throws Exception {
        assertFrameworkProblem(get("/probe/id/abc"), 400, "VALIDATION_FAILED");
    }

    @Test
    void missingParameterUsesSafeProblemContract() throws Exception {
        assertFrameworkProblem(get("/probe/quantity"), 400, "VALIDATION_FAILED");
    }

    @Test
    void responseStatusExceptionDoesNotExposeReason() throws Exception {
        assertFrameworkProblem(get("/probe/status"), 403, "FORBIDDEN");
    }

    @Test
    void unsupportedMediaTypeUsesSafeProblemContract() throws Exception {
        assertFrameworkProblem(post("/probe/validate").contentType(MediaType.TEXT_PLAIN).content("private"),
                415, "UNSUPPORTED_MEDIA_TYPE");
    }

    @Test
    void otherFrameworkStatusesKeepTheirHttpSemantics() throws Exception {
        assertFrameworkProblem(get("/probe/status/406"), 406, "NOT_ACCEPTABLE");
        assertFrameworkProblem(get("/probe/status/413"), 413, "PAYLOAD_TOO_LARGE");
        assertFrameworkProblem(get("/probe/status/422"), 422, "UNPROCESSABLE_CONTENT");
    }

    private void assertFrameworkProblem(MockHttpServletRequestBuilder request, int status, String code)
            throws Exception {
        mvc.perform(request.header("X-Correlation-Id", "framework-42"))
                .andExpect(status().is(status))
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(header().string("X-Correlation-Id", "framework-42"))
                .andExpect(jsonPath("$.status").value(status))
                .andExpect(jsonPath("$.code").value(code))
                .andExpect(jsonPath("$.correlationId").value("framework-42"))
                .andExpect(jsonPath("$.detail", org.hamcrest.Matchers.not(containsString("abc"))))
                .andExpect(content().string(org.hamcrest.Matchers.not(containsString("private"))));
    }

    @RestController
    static class ProbeController {
        @GetMapping("/probe/business")
        String business() { throw new BusinessException(ErrorCode.STATE_CONFLICT, "Already reserved"); }
        @GetMapping("/probe/unexpected")
        String unexpected() { throw new IllegalStateException("secret"); }
        @GetMapping("/probe/mdc")
        String mdc() { return MDC.get("correlationId"); }
        @PostMapping("/probe/validate")
        String validate(@Valid @RequestBody Input input) { return input.name(); }
        @GetMapping("/probe/quantity")
        int quantity(@RequestParam @Min(1) int quantity) { return quantity; }
        @GetMapping("/probe/id/{id}")
        String id(@PathVariable UUID id) { return id.toString(); }
        @GetMapping("/probe/status")
        String responseStatus() { throw new ResponseStatusException(HttpStatus.FORBIDDEN, "private-reason"); }
        @GetMapping("/probe/status/{status}")
        String responseStatus(@PathVariable int status) {
            throw new ResponseStatusException(HttpStatus.valueOf(status), "private-reason");
        }
        @GetMapping("/internal/probe")
        String internal() { return "ok"; }
    }

    record Input(@NotBlank String name) {}
}
