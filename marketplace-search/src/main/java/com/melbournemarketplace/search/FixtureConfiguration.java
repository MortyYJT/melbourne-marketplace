package com.melbournemarketplace.search;

import co.elastic.clients.elasticsearch.ElasticsearchClient;

import com.fasterxml.jackson.databind.ObjectMapper;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationRunner;
import org.springframework.context.annotation.*;
import org.springframework.core.io.Resource;

import java.util.UUID;

@Configuration(proxyBeanMethods = false)
@Profile("fixture")
class FixtureConfiguration {
    @Bean
    ApplicationRunner loadFixture(
            SearchIndex indexer,
            ElasticsearchClient es,
            ObjectMapper json,
            @Value("${marketplace.search.fixture-file:classpath:search/demo-snapshots.json}")
                    Resource input) {
        return args -> {
            Snapshot[] snapshots;
            try (var stream = input.getInputStream()) {
                snapshots = json.readValue(stream, Snapshot[].class);
            }
            String generation = indexer.create(UUID.randomUUID().toString());
            for (var snapshot : snapshots) indexer.write(generation, snapshot);
            es.indices().refresh(r -> r.index(generation));
            indexer.activate(generation);
        };
    }
}
