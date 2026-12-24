package com.melbournemarketplace.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class ContactHttpTests extends AppInfrastructure {
    @LocalServerPort int port;
    @Autowired ObjectMapper json;
    @Autowired JdbcTemplate jdbc;
    private AuthHttp api;
    private String access;
    private UUID owner;

    @BeforeEach
    void setUp() throws Exception {
        api = new AuthHttp(port, json);
        owner = UUID.fromString(api.register().required("userId").asText());
        access = api.expect(api.login(), 200).required("accessToken").asText();
    }

    private JsonNode contacts(String token, UUID claimedUser) throws Exception {
        var response = api.profile("GET", "/contacts", token, null, claimedUser);
        var body = api.expect(response, 200);
        assertThat(response.headers().firstValue("Cache-Control").orElseThrow()).contains("no-store");
        assertThat(body.isArray()).isTrue();
        for (var item : body) {
            assertThat(item.size()).isEqualTo(2);
            assertThat(item.required("channel").isTextual()).isTrue();
            assertThat(item.required("value").isTextual()).isTrue();
        }
        return body;
    }

    @Test
    void loginEmailIsIndependentAndOnlyTheOwnerSeesReplacements() throws Exception {
        assertThat(contacts(access, null).size()).isZero();
        var other = new AuthHttp(port, json);
        var otherId = UUID.fromString(other.register().required("userId").asText());
        var otherToken = other.expect(other.login(), 200).required("accessToken").asText();
        for (int i = 0; i < 2; i++) {
            var value = UUID.randomUUID() + "@example.invalid";
            var response = api.profile("PUT", "/contacts/EMAIL", access, Map.of("value", value), otherId);
            assertThat(response.statusCode()).isEqualTo(204);
            assertThat(response.body().isEmpty()).isTrue();
            var mine = contacts(access, otherId);
            assertThat(mine.size()).isOne();
            assertThat(mine.get(0).required("channel").asText()).isEqualTo("EMAIL");
            assertThat(mine.get(0).required("value").asText().equals(value)).isTrue();
            assertThat(contacts(otherToken, owner).size()).isZero();
            var profile = api.expect(api.me(access), 200);
            assertThat(profile.required("email").asText().equals(api.email)).isTrue();
            assertThat(profile.toString().contains(value)).isFalse();
        }
        assertThat(jdbc.queryForObject("SELECT count(*) FROM user_contacts WHERE user_id=?",
                Integer.class, owner)).isOne();
    }

    @Test
    void rejectsAnonymousRequestsInvalidChannelsAndUnexpectedFields() throws Exception {
        var value = UUID.randomUUID().toString();
        var valid = Map.of("value", value);
        api.expect(api.profile("GET", "/contacts", null, null, owner), 401);
        api.expect(api.profile("PUT", "/contacts/PHONE", null, valid, owner), 401);
        for (var channel : new String[]{"phone", "UNKNOWN", "PHONE%20"}) {
            api.expect(api.profile("PUT", "/contacts/" + channel, access, valid, owner), 400);
        }
        for (Object body : new Object[]{Map.of(), Map.of("value", value, "userId", owner),
                Map.of("value", 123), Map.of("value", value, "channel", "PHONE")}) {
            var response = api.profile("PUT", "/contacts/PHONE", access, body, null);
            api.expect(response, 400);
            assertThat(response.body().contains(value)).isFalse();
        }
        for (String invalid : new String[]{"", " \t\n", String.valueOf((char) 0)}) {
            api.expect(api.profile("PUT", "/contacts/PHONE", access, Map.of("value", invalid), null), 422);
        }
        assertThat(contacts(access, null).size()).isZero();
    }

    @Test
    void everyUnicodeWhiteSpaceCharacterIsRejectedByHttpAndTheDatabase() throws Exception {
        int[] spaces = {0x00a0, 0x2007, 0x202f, 9, 10, 11, 12, 13, 28, 29, 30, 31, 32, 0x85, 0x1680,
                0x2000, 0x2001, 0x2002, 0x2003, 0x2004, 0x2005, 0x2006, 0x2008, 0x2009, 0x200a,
                0x2028, 0x2029, 0x205f, 0x3000};
        for (int codePoint : spaces) {
            var blank = Character.toString(codePoint).repeat(2);
            api.expect(api.profile("PUT", "/contacts/WECHAT", access, Map.of("value", blank), null), 422);
            assertThatThrownBy(() -> jdbc.update("""
                    INSERT INTO user_contacts(user_id,channel,contact_value) VALUES (?,'WECHAT',?)
                    """, owner, blank)).as("U+%04X", codePoint).isInstanceOf(DataIntegrityViolationException.class);
        }
    }

    @Test
    void directBlankUpdateCannotReplaceAnExistingContact() {
        var first = UUID.randomUUID().toString();
        jdbc.update("INSERT INTO user_contacts(user_id,channel,contact_value) VALUES (?,'WECHAT',?)", owner, first);
        assertThatThrownBy(() -> jdbc.update("""
                UPDATE user_contacts SET contact_value=chr(160)||chr(8199)||chr(8239) WHERE user_id=?
                """, owner)).isInstanceOf(DataIntegrityViolationException.class);
        assertThat(jdbc.queryForObject("SELECT contact_value=? FROM user_contacts WHERE user_id=?",
                Boolean.class, first, owner)).isTrue();
    }

    @Test
    void substantiveLatinAndHanTextCanBeCreatedAndReplacedWithoutFormatRules() throws Exception {
        for (var text : new String[]{"Sample label", "\u6d4b\u8bd5", "A\u00a0\u4e2d\u2007B"}) {
            var value = text.repeat(2);
            assertThat(api.profile("PUT", "/contacts/PHONE", access, Map.of("value", value), null).statusCode())
                    .isEqualTo(204);
            assertThat(contacts(access, null).get(0).required("value").asText().equals(value)).isTrue();
        }
    }
}
