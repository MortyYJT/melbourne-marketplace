package com.melbournemarketplace.trade;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import com.melbournemarketplace.common.Ids;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;

import java.util.UUID;

@SpringBootTest(
        properties = {"marketplace.governance.enabled=true", "marketplace.governance.hot-offers=1"})
@AutoConfigureMockMvc
class OfferGovernanceTests extends TradeInfrastructureTest {
    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate jdbc;

    @Test
    void hotOfferRejectionDoesNotConsumeIdempotencyKey() throws Exception {
        UUID listing = Ids.newId(),
                seller = Ids.newId(),
                buyer = Ids.newId(),
                rejectedBuyer = Ids.newId();
        jdbc.update(
                "INSERT INTO tradable_listings VALUES (?,?,'ELIGIBLE',NULL,1,clock_timestamp())",
                listing,
                seller);
        mvc.perform(
                        post("/api/v1/listings/" + listing + "/offers")
                                .with(jwt().jwt(token -> token.subject(buyer.toString())))
                                .header("Idempotency-Key", UUID.randomUUID())
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("{\"amountCents\":100}"))
                .andExpect(status().isCreated());
        UUID key = UUID.randomUUID();
        mvc.perform(
                        post("/api/v1/listings/" + listing + "/offers")
                                .with(jwt().jwt(token -> token.subject(rejectedBuyer.toString())))
                                .header("Idempotency-Key", key)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("{\"amountCents\":100}"))
                .andExpect(status().isTooManyRequests())
                .andExpect(header().string("Retry-After", "1"))
                .andExpect(jsonPath("$.code").value("RATE_LIMITED"));
        assertThat(
                        jdbc.queryForObject(
                                "SELECT count(*) FROM idempotency_keys WHERE user_id=? AND"
                                    + " request_key=?",
                                Integer.class,
                                rejectedBuyer,
                                key))
                .isZero();
        assertThat(
                        jdbc.queryForObject(
                                "SELECT count(*) FROM offers WHERE listing_id=?",
                                Integer.class,
                                listing))
                .isEqualTo(1);
    }
}
