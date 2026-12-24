package com.melbournemarketplace.listing;

import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import com.melbournemarketplace.common.Ids;
import java.sql.Connection;
import java.util.ArrayList;
import java.util.UUID;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;

// A real exhausted Hikari pool, through MyBatis (browse) and a @Transactional command (publish).
@SpringBootTest(properties = {"spring.datasource.hikari.maximum-pool-size=2",
        "spring.datasource.hikari.connection-timeout=250"})
@AutoConfigureMockMvc
class ListingPoolUnavailableTests extends ListingInfrastructureTest {
    static final String DATABASE_UNAVAILABLE = "Database is temporarily unavailable; retry shortly.";
    @Autowired MockMvc mvc;
    @Autowired DataSource dataSource;

    @Test
    void exhaustedPoolAnswers503ForQueriesAndTransactions() throws Exception {
        var held = new ArrayList<Connection>();
        try {
            for (int i = 0; i < 2; i++) held.add(dataSource.getConnection());
            mvc.perform(get("/api/v1/listings"))
                    .andExpect(status().isServiceUnavailable())
                    .andExpect(header().string("Retry-After", "1"))
                    .andExpect(jsonPath("$.code").value("UPSTREAM_UNAVAILABLE"))
                    .andExpect(jsonPath("$.detail").value(DATABASE_UNAVAILABLE));
            UUID owner = Ids.newId();
            mvc.perform(post("/api/v1/listings/" + Ids.newId() + "/publish")
                            .with(jwt().jwt(token -> token.subject(owner.toString())))
                            .header("Idempotency-Key", UUID.randomUUID())
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"expectedContentVersion\":1}"))
                    .andExpect(status().isServiceUnavailable())
                    .andExpect(jsonPath("$.code").value("UPSTREAM_UNAVAILABLE"))
                    .andExpect(jsonPath("$.detail").value(DATABASE_UNAVAILABLE));
        } finally {
            for (var connection : held) connection.close();
        }
    }

    @Test
    void statementTimeoutUnderTableLockAnswers503() throws Exception {
        // ListingMapper.find has a 2 s statement timeout; under a table lock it fails as
        // QueryTimeoutException, which used to fall through to 500.
        try (var lock = dataSource.getConnection()) {
            lock.setAutoCommit(false);
            try (var statement = lock.createStatement()) {
                statement.execute("LOCK TABLE listings IN ACCESS EXCLUSIVE MODE");
            }
            mvc.perform(get("/api/v1/listings/" + Ids.newId()))
                    .andExpect(status().isServiceUnavailable())
                    .andExpect(header().string("Retry-After", "1"))
                    .andExpect(jsonPath("$.detail").value(DATABASE_UNAVAILABLE));
            lock.rollback();
        }
    }
}
