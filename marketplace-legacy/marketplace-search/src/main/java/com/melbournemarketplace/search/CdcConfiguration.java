package com.melbournemarketplace.search;

import co.elastic.clients.elasticsearch.ElasticsearchClient;

import com.fasterxml.jackson.databind.ObjectMapper;

import org.elasticsearch.client.RestClient;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.actuate.health.*;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.sql.DriverManager;
import java.time.Duration;

@Configuration(proxyBeanMethods = false)
@Profile("cdc-local")
@ConditionalOnProperty(name = "marketplace.cdc.enabled", havingValue = "true")
@EnableConfigurationProperties(CdcSettings.class)
class CdcConfiguration {
    @Bean
    CdcRuntime cdcRuntime(
            CdcSettings settings,
            SearchIndex indices,
            ObjectMapper json,
            ElasticsearchClient es,
            RestClient rest,
            CdcSnapshotMapper mapper) {
        var db =
                new JdbcTemplate(
                        new DriverManagerDataSource(
                                settings.jdbcUrl(), settings.username(), settings.password()));
        return new CdcRuntime(settings, db, indices, json, es, rest, mapper, new CdcProgress());
    }

    @Bean
    HealthIndicator cdcHealthIndicator(CdcRuntime runtime, CdcSettings settings) {
        return () ->
                (runtime.running() && runtime.progress.failure == null
                                ? Health.up()
                                : Health.down())
                        .withDetail("generation", settings.generation())
                        .withDetail("snapshotComplete", runtime.progress.snapshotComplete)
                        .withDetail("acknowledgedLsn", runtime.progress.acknowledgedLsn)
                        .withDetail("bulkRetries", runtime.progress.retries.get())
                        .withDetail(
                                "state", runtime.progress.failure == null ? "following" : "halted")
                        .build();
    }

    @Bean
    ApplicationRunner cdcCommands(
            CdcRuntime runtime,
            ConfigurableApplicationContext context,
            @Value("${marketplace.cdc.action:follow}") String action,
            @Value("${marketplace.cdc.rebuild-jdbc-url:}") String adminUrl,
            @Value("${marketplace.cdc.rebuild-username:postgres}") String adminUser,
            @Value("${marketplace.cdc.rebuild-password:}") String adminPassword) {
        return args -> {
            switch (action) {
                case "follow" -> runtime.start();
                case "rebuild" -> {
                    if (adminUrl.isBlank())
                        throw new IllegalArgumentException(
                                "Rebuild needs an explicit local admin JDBC URL for the"
                                        + " fixture-write pause");
                    runtime.start();
                    try (var connection =
                            DriverManager.getConnection(adminUrl, adminUser, adminPassword)) {
                        runtime.operations().promote(connection, Duration.ofMinutes(2));
                    }
                    LoggerFactory.getLogger(CdcConfiguration.class)
                            .info(
                                    "CDC generation promoted; old generation is retained until"
                                            + " deliberately retired");
                }
                case "reconcile" -> {
                    var report = runtime.operations().reconcile();
                    LoggerFactory.getLogger(CdcConfiguration.class)
                            .info("CDC reconciliation: {}", report);
                    if (!report.clean())
                        throw new IllegalStateException(
                                "CDC reconciliation found mismatches; rebuild, do not patch"
                                        + " versions");
                    context.close();
                }
                case "retire" -> {
                    runtime.retire();
                    context.close();
                }
                default ->
                        throw new IllegalArgumentException("Unknown local CDC action: " + action);
            }
        };
    }
}
