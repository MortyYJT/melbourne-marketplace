package com.melbournemarketplace.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.melbournemarketplace.common.Ids;
import com.melbournemarketplace.listing.Suburbs;
import com.melbournemarketplace.user.UserAccounts;
import java.io.IOException;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestComponent;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.transaction.annotation.Transactional;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(CrossModuleTransactionTests.Fixture.class)
class CrossModuleTransactionTests extends AppInfrastructure {
    @Autowired Fixture fixture;
    @Autowired JdbcTemplate jdbc;
    @Autowired UserAccounts users;
    @Autowired PasswordEncoder passwords;

    record Seed(UUID user, UUID suburb) {
        Seed() {
            this(Ids.newId(), Ids.newId());
        }

        String email() {
            return user + "@example.invalid";
        }
    }

    // Seed through the module APIs without shipping a fixture endpoint in the app.
    @TestComponent
    static class Fixture {
        private final Suburbs suburbs;
        private final UserAccounts users;

        Fixture(Suburbs suburbs, UserAccounts users) {
            this.suburbs = suburbs;
            this.users = users;
        }

        @Transactional
        public void failWithCheckedException(Seed seed, String hash) throws IOException {
            create(seed, seed.email(), hash);
            throw new IOException("serialization failed");
        }

        @Transactional
        public void failWithRuntimeException(Seed seed, String hash) {
            create(seed, seed.email(), hash);
            throw new IllegalStateException("after both writes");
        }

        @Transactional
        public void create(Seed seed, String email, String hash) {
            suburbs.add(seed.suburb(), seed.suburb().toString(), "Test suburb", "0300", "test", -37.8, 144.9);
            users.create(seed.user(), email, hash, "Test account", seed.suburb());
        }
    }

    @Test
    void bothOwnersCommitAndTheProfileReferencesTheNewSuburb() {
        var seed = new Seed();
        fixture.create(seed, seed.email(), hash());
        assertThat(jdbc.queryForObject("""
                SELECT s.postcode FROM users u JOIN suburbs s ON u.default_suburb_id = s.id
                WHERE u.id = ? AND s.id = ?
                """, String.class, seed.user(), seed.suburb())).isEqualTo("0300");
    }

    @Test
    void exceptionAfterTheSecondWriteRollsBackBothOwners() {
        var seed = new Seed();
        var hash = hash();
        assertThatThrownBy(() -> fixture.failWithRuntimeException(seed, hash))
                .isInstanceOf(IllegalStateException.class).hasMessage("after both writes");
        assertAbsent(seed);
    }

    @Test
    void checkedFailureAfterBothWritesAlsoRollsBack() {
        var seed = new Seed();
        var hash = hash();
        assertThatThrownBy(() -> fixture.failWithCheckedException(seed, hash))
                .isInstanceOf(IOException.class).hasMessage("serialization failed");
        assertAbsent(seed);
    }

    @Test
    void failedUserInsertAlsoRollsBackTheSuburb() {
        var existing = Ids.newId();
        var hash = hash();
        users.create(existing, existing + "@example.invalid", hash, "Existing", null);
        var seed = new Seed();
        assertThatThrownBy(() -> fixture.create(seed, existing + "@EXAMPLE.INVALID", hash))
                .isInstanceOf(DuplicateKeyException.class);
        assertAbsent(seed);
    }

    @Test
    void defaultSuburbMustExist() {
        var seed = new Seed();
        var hash = hash();
        assertThatThrownBy(() -> users.create(seed.user(), seed.email(), hash, "Test", seed.suburb()))
                .isInstanceOf(DataIntegrityViolationException.class);
        assertAbsent(seed);
    }

    private String hash() {
        return passwords.encode(UUID.randomUUID().toString());
    }

    private void assertAbsent(Seed seed) {
        assertThat(jdbc.queryForObject("SELECT count(*) FROM users WHERE id = ?", Long.class, seed.user())).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM suburbs WHERE id = ?", Long.class, seed.suburb())).isZero();
    }
}
