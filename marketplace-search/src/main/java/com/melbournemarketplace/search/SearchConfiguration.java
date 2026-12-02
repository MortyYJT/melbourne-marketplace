package com.melbournemarketplace.search;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import co.elastic.clients.json.jackson.JacksonJsonpMapper;
import co.elastic.clients.transport.rest_client.RestClientTransport;

import com.fasterxml.jackson.databind.ObjectMapper;

import org.apache.http.HttpHost;
import org.elasticsearch.client.RestClient;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.*;

@Configuration(proxyBeanMethods = false)
class SearchConfiguration {
    @Bean(destroyMethod = "")
    RestClient searchRestClient(
            @Value("${marketplace.search.es-uri:http://localhost:9200}") String uri) {
        return RestClient.builder(HttpHost.create(uri))
                .setRequestConfigCallback(
                        config -> config.setConnectTimeout(1000).setSocketTimeout(2000))
                .build();
    }

    @Bean(destroyMethod = "close")
    RestClientTransport searchTransport(ObjectMapper json, RestClient searchRestClient) {
        return new RestClientTransport(searchRestClient, new JacksonJsonpMapper(json));
    }

    @Bean
    ElasticsearchClient elasticsearchClient(RestClientTransport transport) {
        return new ElasticsearchClient(transport);
    }
}
