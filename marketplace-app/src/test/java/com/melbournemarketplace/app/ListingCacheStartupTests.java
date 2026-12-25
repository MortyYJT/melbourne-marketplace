package com.melbournemarketplace.app;

import static com.melbournemarketplace.app.ListingCache.Result.UNAVAILABLE;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.melbournemarketplace.app.ListingCache.AbsenceCheck;
import com.melbournemarketplace.app.ListingCache.Lease;
import com.melbournemarketplace.app.ListingCache.Revision;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.convert.ApplicationConversionService;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.core.env.MapPropertySource;

class ListingCacheStartupTests {
    @Test
    void missingOptionalNameDoesNotPreventStartupOrAuthorizeWork(@TempDir Path directory) throws Exception {
        var hosts = Files.writeString(directory.resolve("hosts"), "127.0.0.1 localhost auth.test\n");
        var output = directory.resolve("startup.log");
        var process = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-Djdk.net.hosts.file=" + hosts, "-cp", System.getProperty("surefire.test.class.path"),
                Probe.class.getName()).redirectErrorStream(true).redirectOutput(output.toFile()).start();
        try {
            assertThat(process.waitFor(30, TimeUnit.SECONDS)).isTrue();
            assertThat(process.exitValue()).as(Files.readString(output)).isZero();
        } finally {
            if (process.isAlive()) process.destroyForcibly();
        }
    }

    // The private host map belongs to this JVM only.
    public static class Probe {
        public static void main(String[] args) {
            String address = "redis://cache.test:6379";
            String auth = "redis://auth.test:6379";
            try (var context = new AnnotationConfigApplicationContext()) {
                context.getEnvironment().getPropertySources().addFirst(new MapPropertySource("isolated",
                        Map.of("marketplace.auth.redis-address", auth, "marketplace.listings.cache.redis-address", address)));
                context.getBeanFactory().setConversionService(new ApplicationConversionService());
                context.register(ListingCache.class);
                context.refresh();
                var cache = context.getBean(ListingCache.class);
                var id = UUID.randomUUID();
                var revision = new Revision(id, 1, 1);
                var absent = new AbsenceCheck(id);
                var token = UUID.randomUUID();
                assertThat(cache.read(revision)).isEqualTo(UNAVAILABLE);
                assertThat(cache.read(absent)).isEqualTo(UNAVAILABLE);
                assertThat(cache.begin(revision)).isEqualTo(UNAVAILABLE);
                assertThat(cache.begin(absent)).isEqualTo(UNAVAILABLE);
                assertThat(cache.release(new Lease(revision, token))).isEqualTo(UNAVAILABLE);
                assertThat(cache.confirmMissing(new Lease(absent, token))).isEqualTo(UNAVAILABLE);
                assertThat(cache.invalidate(id, 2)).isEqualTo(UNAVAILABLE);
            }
            assertThatThrownBy(() -> new ListingCache("http://cache.test:6379", "", auth, Duration.ofMillis(300)))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> new ListingCache(address, "", auth, Duration.ZERO))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> new ListingCache(address, "", address, Duration.ofMillis(300)))
                    .isInstanceOf(IllegalArgumentException.class);
        }
    }
}
