package com.melbournemarketplace.listing;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import org.apache.ibatis.executor.Executor;
import org.apache.ibatis.mapping.MappedStatement;
import org.apache.ibatis.plugin.*;
import org.apache.ibatis.session.ResultHandler;
import org.apache.ibatis.session.RowBounds;
import org.junit.jupiter.api.Test;
import org.redisson.api.RedissonClient;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;

import static org.assertj.core.api.Assertions.assertThat;

/** Opt-in experiment: only the disposable PostgreSQL/Redis containers below are modified. */
@SpringBootTest
@Import(ReadBaselineIT.MeasurementConfiguration.class)
class ReadBaselineIT extends ListingInfrastructureTest {
    @Autowired JdbcTemplate jdbc;
    @Autowired ListingService service;
    @Autowired RedissonClient redis;
    @Autowired DetailQueries counter;
    record Query(String sql, Object... parameters) {}
    @Test
    void capturePlansAndDetailGroups() throws Exception {
        jdbc.execute("""
                INSERT INTO listings (id,seller_id,title,description,category,condition,price_cents,image_refs,suburb,
                    status,content_version,tradability_version,archived,created_at,updated_at)
                SELECT ('01950000-0000-7000-8000-'||lpad(to_hex(i),12,'0'))::uuid,
                    ('01950000-0000-7000-9000-'||lpad(to_hex((i/13)%100),12,'0'))::uuid,
                    'Desk '||i,'Synthetic baseline listing',
                    (ARRAY['furniture','electronics','books','clothing','sports'])[(i/7)%5+1],
                    'GOOD',(i::bigint*7919)%1000000,ARRAY['demo/desk.jpg'],'Carlton',
                    CASE WHEN i%20<12 THEN 'AVAILABLE' WHEN i%20<14 THEN 'RESERVED' WHEN i%20<16 THEN 'SOLD'
                        WHEN i%20<18 THEN 'OFFLINE' ELSE 'DRAFT' END,
                    1,CASE WHEN i%20>=18 THEN 0 ELSE 1 END,i%31=0,
                    TIMESTAMPTZ '2026-12-01T00:00:00Z'+(i/4)*interval '1 second',
                    TIMESTAMPTZ '2026-12-01T00:00:00Z'+(i/4)*interval '1 second'
                FROM generate_series(1,30000) AS i
                """);
        jdbc.execute("ANALYZE listings");
        UUID id = jdbc.queryForObject("SELECT id FROM listings WHERE status='AVAILABLE' AND NOT archived ORDER BY id LIMIT 1", UUID.class);
        UUID owner = jdbc.queryForObject("SELECT seller_id FROM listings WHERE id=?", UUID.class, id);
        String select = "SELECT " + ListingMapper.COLUMNS + " FROM listings ";
        var queries = new LinkedHashMap<String, Query>();
        queries.put("public-newest", new Query(select + "WHERE NOT archived AND status=? ORDER BY created_at DESC,id DESC LIMIT 20 OFFSET 0", "AVAILABLE"));
        queries.put("public-price-asc", new Query(select + "WHERE NOT archived AND status=? ORDER BY price_cents ASC,created_at DESC,id DESC LIMIT 20 OFFSET 0", "AVAILABLE"));
        queries.put("public-price-desc", new Query(select + "WHERE NOT archived AND status=? ORDER BY price_cents DESC,created_at DESC,id DESC LIMIT 20 OFFSET 0", "AVAILABLE"));
        queries.put("public-category", new Query(select + "WHERE NOT archived AND status=? AND category=? ORDER BY created_at DESC,id DESC LIMIT 20 OFFSET 0", "AVAILABLE", "furniture"));
        queries.put("mine", new Query(select + "WHERE seller_id=? AND NOT archived ORDER BY created_at DESC,id DESC LIMIT 20 OFFSET 0", owner));
        queries.put("detail", new Query(select + "WHERE id=?", id));
        queries.put("public-count", new Query("SELECT count(*) FROM listings WHERE NOT archived AND status=?", "AVAILABLE"));
        queries.put("category-count", new Query("SELECT count(*) FROM listings WHERE NOT archived AND status=? AND category=?", "AVAILABLE", "furniture"));
        queries.put("mine-count", new Query("SELECT count(*) FROM listings WHERE seller_id=? AND NOT archived", owner));
        var report = new StringBuilder("PostgreSQL ").append(jdbc.queryForObject("SHOW server_version", String.class))
                .append("; Java ").append(System.getProperty("java.version")).append("; ").append(Instant.now()).append('\n')
                .append("30000 synthetic rows; shared_buffers=").append(jdbc.queryForObject("SHOW shared_buffers", String.class))
                .append("; work_mem=").append(jdbc.queryForObject("SHOW work_mem", String.class)).append('\n');
        // Compare the measured index change in this disposable DB, without touching a developer DB.
        jdbc.execute("DROP INDEX listings_public_price");
        report.append("\n=== Before price index ===\n");
        capture(queries, report);
        var migration = new ClassPathResource("db/migration/V3__public_price_order.sql");
        try (var input = migration.getInputStream()) {
            jdbc.execute(new String(input.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8));
        }
        report.append("\n=== After price index ===\n");
        capture(queries, report);
        report.append("\nPrice index size: ").append(jdbc.queryForObject("SELECT pg_size_pretty(pg_relation_size('listings_public_price'))", String.class)).append('\n');

        // Warm both Java paths/connections; measure below HTTP/JWT with identical anonymous visibility rules.
        for (int i=0; i<200; i++) { service.loadVisible(id,null); service.get(id,null); }
        for (int round=0; round<3; round++) {
            redis.getBucket("listing:public-detail:v1:"+id).delete();
            service.get(id,null);
            if (round%2==0) { measure("A database",()->service.loadVisible(id,null),report); measure("B cache",()->service.get(id,null),report); }
            else { measure("B cache",()->service.get(id,null),report); measure("A database",()->service.loadVisible(id,null),report); }
        }
        Path directory = Path.of("target/read-baseline");
        Files.createDirectories(directory);
        Files.writeString(directory.resolve("baseline.txt"), report);
        System.out.println("Read baseline: target/read-baseline/baseline.txt");
    }
    private void capture(LinkedHashMap<String, Query> queries, StringBuilder report) {
        queries.forEach((name,query)-> {
            report.append("\n--- ").append(name).append(" ---\n").append(query.sql()).append('\n');
            jdbc.query("EXPLAIN (ANALYZE, BUFFERS) "+query.sql(), row -> {
                report.append(row.getString(1)).append('\n');
            },query.parameters());
        });
    }
    private void measure(String group, Supplier<Listing> read, StringBuilder report) {
        int samples=500;
        long[] nanos=new long[samples];
        counter.count.set(0);
        for(int i=0;i<samples;i++) {
            long start=System.nanoTime();
            assertThat(read.get().status()).isEqualTo(ListingStatus.AVAILABLE);
            nanos[i]=System.nanoTime()-start;
        }
        Arrays.sort(nanos);
        report.append(String.format(java.util.Locale.ROOT,"%n%s: n=%d p50=%.3fms p95=%.3fms p99=%.3fms SQL detail queries=%d%n",
                group,samples,nanos[samples/2]/1e6,nanos[(int)(samples*.95)-1]/1e6,nanos[(int)(samples*.99)-1]/1e6,counter.count.get()));
    }
    @TestConfiguration(proxyBeanMethods=false)
    static class MeasurementConfiguration {
        @Bean DetailQueries detailQueries() { return new DetailQueries(); }
    }
    @Intercepts(@Signature(type=Executor.class,method="query",args={MappedStatement.class,Object.class,RowBounds.class,ResultHandler.class}))
    static class DetailQueries implements Interceptor {
        final AtomicInteger count=new AtomicInteger();
        @Override public Object intercept(Invocation invocation) throws Throwable {
            if (((MappedStatement)invocation.getArgs()[0]).getId().equals(ListingMapper.class.getName()+".find")) count.incrementAndGet();
            return invocation.proceed();
        }
    }
}
