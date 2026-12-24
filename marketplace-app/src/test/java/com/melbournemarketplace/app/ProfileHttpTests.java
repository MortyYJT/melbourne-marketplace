package com.melbournemarketplace.app;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.Collections;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class ProfileHttpTests extends AppInfrastructure {
    @Autowired JdbcTemplate jdbc;
    private AuthHttp api;
    private JsonNode account;
    private String token;

    @BeforeEach
    void setUp(@LocalServerPort int port, @Autowired ObjectMapper json) throws Exception {
        api = new AuthHttp(port, json);
        account = api.register();
        token = api.expect(api.login(), 200).required("accessToken").asText();
    }

    @Test
    void aPartialEditOnlyChangesTheAuthenticatedAccountAndSuppliedFields() throws Exception {
        var other = UUID.randomUUID();
        jdbc.update("INSERT INTO users(id,email,password_hash,display_name) VALUES (?,?,'test','Other')",
                other, other + "@example.invalid");
        var suburb = UUID.randomUUID();
        jdbc.update("INSERT INTO suburbs VALUES (?,?,'Test','0300','1',0,0)", suburb, suburb.toString());
        var name = Map.of("displayName", "Edited");
        api.expect(api.profile("PATCH", "", null, name, other), 401);
        var first = api.expect(api.profile("PATCH", "", token, name, other), 200);
        assertThat(first.size()).isEqualTo(3);
        assertThat(first.required("displayName").asText()).isEqualTo("Edited");
        assertThat(first.required("userId")).isEqualTo(account.required("userId"));
        var edited = api.expect(api.profile("PATCH", "", token, Map.of("defaultSuburbId", suburb), other), 200);
        assertThat(edited.size()).isEqualTo(4);
        assertThat(edited.required("defaultSuburbId").asText()).isEqualTo(suburb.toString());
        assertThat(edited.required("displayName").asText()).isEqualTo("Edited");
        assertThat(edited.required("email").asText().equals(api.email)).isTrue();
        assertThat(api.expect(api.profile("PATCH", "", token, Map.of(), other), 200).equals(edited)).isTrue();
        assertThat(api.expect(api.me(token), 200).equals(edited)).isTrue();
        assertThat(jdbc.queryForObject("SELECT display_name FROM users WHERE id=?", String.class, other))
                .isEqualTo("Other");
    }

    @Test
    void invalidFieldsAndUnknownSuburbsLeaveTheProfileIntact() throws Exception {
        for (Object body : new Object[]{Map.of("userId", UUID.randomUUID()), Map.of("email", api.email),
                Map.of("password", api.password), Map.of("displayName", 4), Map.of("defaultSuburbId", "1-2-3-4-5"),
                Collections.singletonMap("defaultSuburbId", null)}) {
            api.expect(api.profile("PATCH", "", token, body, null), 400);
        }
        api.expect(api.profile("PATCH", "", token, Map.of("displayName", "   "), null), 422);
        api.expect(api.profile("PATCH", "", token,
                Map.of("displayName", "Changed", "defaultSuburbId", UUID.randomUUID()), null), 422);
        assertThat(api.expect(api.me(token), 200).equals(account)).isTrue();
    }
}
