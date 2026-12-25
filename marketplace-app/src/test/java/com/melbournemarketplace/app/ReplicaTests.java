package com.melbournemarketplace.app;

import static org.assertj.core.api.Assertions.assertThat;

import com.melbournemarketplace.MarketplaceApplication;
import com.melbournemarketplace.user.UserAccounts;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.SpringApplication;
import org.springframework.jdbc.core.JdbcTemplate;

class ReplicaTests extends AppInfrastructure {
    @Test
    void twoApplicationProcessesMigrateOnceAndReadEachOthersCommits(@TempDir Path directory) throws Exception {
        var database = "replicas";
        var creation = POSTGRES.execInContainer("createdb", "-U", POSTGRES.getUsername(), database);
        assertThat(creation.getExitCode()).as(creation.getStderr()).isZero();
        var url = "jdbc:postgresql://" + POSTGRES.getHost() + ":" + POSTGRES.getMappedPort(5432) + "/" + database;
        var key = directory.resolve("public.pem");
        writeKey(key, "PUBLIC", KEYS.getPublic().getEncoded());
        writeKey(directory.resolve("private.pem"), "PRIVATE", KEYS.getPrivate().getEncoded());
        var first = UUID.randomUUID();
        var second = UUID.randomUUID();
        var firstLog = directory.resolve("first.log");
        var secondLog = directory.resolve("second.log");
        var a = start(url, key, first, second, firstLog);
        try {
            var b = start(url, key, second, first, secondLog);
            try {
                assertThat(a.pid()).isNotEqualTo(b.pid());
                checkResult(a, firstLog);
                checkResult(b, secondLog);
            } finally {
                b.destroyForcibly();
            }
        } finally {
            a.destroyForcibly();
        }
    }

    private void checkResult(Process process, Path log) throws Exception {
        boolean finished = process.waitFor(90, TimeUnit.SECONDS);
        String output = Files.readString(log);
        System.out.print(output);
        assertThat(finished).isTrue();
        assertThat(process.exitValue()).isZero();
        assertThat(output).contains("Replica pid=" + process.pid());
    }

    private Process start(String url, Path key, UUID mine, UUID peer, Path log) throws Exception {
        var builder = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-Xmx192m", "-XX:ActiveProcessorCount=2", "-cp", System.getProperty("surefire.test.class.path"),
                Replica.class.getName(), mine.toString(), peer.toString());
        var env = builder.environment();
        env.put("SPRING_DATASOURCE_URL", url);
        env.put("SPRING_DATASOURCE_USERNAME", POSTGRES.getUsername());
        env.put("SPRING_DATASOURCE_PASSWORD", POSTGRES.getPassword());
        env.put("MARKETPLACE_AUTH_PUBLIC_KEY", key.toUri().toString());
        env.put("MARKETPLACE_AUTH_PRIVATE_KEY", key.resolveSibling("private.pem").toUri().toString());
        env.put("MARKETPLACE_AUTH_ORIGIN", AuthHttp.ORIGIN);
        env.put("MARKETPLACE_AUTH_REDIS_ADDRESS", "redis://" + REDIS.getHost() + ":" + REDIS.getMappedPort(6379));
        return builder.redirectErrorStream(true).redirectOutput(log.toFile()).start();
    }

    // This entry point lives only on the test classpath. No probe endpoint ships with the app.
    public static class Replica {
        public static void main(String[] args) {
            var mine = UUID.fromString(args[0]);
            var peer = UUID.fromString(args[1]);
            try (var app = SpringApplication.run(MarketplaceApplication.class,
                    "--server.port=0", "--server.address=127.0.0.1", "--spring.main.banner-mode=off")) {
                var jdbc = app.getBean(JdbcTemplate.class);
                var tables = jdbc.queryForObject("""
                        SELECT count(*) FROM pg_tables
                         WHERE schemaname=current_schema() AND tablename <> 'flyway_schema_history'
                        """, Integer.class);
                assertThat(tables).isEqualTo(26);
                assertThat(jdbc.queryForList("""
                        SELECT version FROM flyway_schema_history WHERE success ORDER BY installed_rank
                        """, String.class)).containsExactly("1", "2", "3", "4", "5", "6", "7", "8", "9", "10");
                assertThat(jdbc.queryForObject("""
                        SELECT (SELECT count(*) FROM suburbs)=572 AND (SELECT count(*) FROM suburb_distances)=327184
                        """, Boolean.class)).isTrue();
                app.getBean(UserAccounts.class).create(mine, mine + "@example.invalid", "fixture", "Replica", null);
                Awaitility.await().atMost(Duration.ofSeconds(30)).until(() ->
                        jdbc.queryForObject("SELECT count(*) FROM users WHERE id=?", Integer.class, peer) == 1);
                System.out.printf("Replica pid=%d database=%s tables=%d wrote=%s read=%s%n",
                        ProcessHandle.current().pid(), jdbc.queryForObject("SELECT current_database()", String.class),
                        tables, mine, peer);
            }
        }
    }
}
