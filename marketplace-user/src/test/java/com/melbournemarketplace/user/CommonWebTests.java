package com.melbournemarketplace.user;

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
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.web.bind.annotation.*;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest(properties = "marketplace.internal-token=test-secret")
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
        @GetMapping("/internal/probe")
        String internal() { return "ok"; }
    }

    record Input(@NotBlank String name) {}
}
