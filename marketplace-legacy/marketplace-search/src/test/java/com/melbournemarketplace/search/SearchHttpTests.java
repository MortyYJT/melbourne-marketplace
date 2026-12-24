package com.melbournemarketplace.search;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.web.servlet.MockMvc;

@SpringBootTest(properties = "marketplace.search.es-uri=http://127.0.0.1:1")
@AutoConfigureMockMvc
class SearchHttpTests {
    @Autowired MockMvc mvc;

    @Test
    void invalidQueriesAreSafeProblems() throws Exception {
        for (String query :
                new String[] {
                    "size=0",
                    "minPriceCents=100&maxPriceCents=1",
                    "sort=DISTANCE",
                    "originSuburb=Unknown&radiusKm=1",
                    "cursor=not-a-cursor"
                }) {
            mvc.perform(
                            get("/api/v1/search/listings?" + query)
                                    .header("X-Correlation-Id", "query-42"))
                    .andExpect(status().isBadRequest())
                    .andExpect(content().contentTypeCompatibleWith("application/problem+json"))
                    .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"))
                    .andExpect(jsonPath("$.correlationId").value("query-42"));
        }
    }

    @Test
    void esFailureIs503WithoutSqlFallback() throws Exception {
        mvc.perform(get("/api/v1/search/listings?q=chair"))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.code").value("UPSTREAM_UNAVAILABLE"));
    }
}
