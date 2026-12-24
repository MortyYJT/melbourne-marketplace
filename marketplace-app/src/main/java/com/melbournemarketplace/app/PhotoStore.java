package com.melbournemarketplace.app;

import java.io.IOException;
import java.net.URI;
import java.time.Duration;
import java.util.Arrays;
import java.util.Optional;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.stereotype.Component;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.core.exception.SdkException;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.retries.StandardRetryStrategy;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.S3Exception;

@Component
final class PhotoStore {
    @Configuration(proxyBeanMethods = false)
    @ConditionalOnProperty(prefix = "marketplace.storage", name = {"endpoint", "bucket", "access-key", "secret-key"})
    static class StorageConfig {
        @Bean(destroyMethod = "close")
        S3Client privateStorage(@Value("${marketplace.storage.endpoint}") URI endpoint,
                                @Value("${marketplace.storage.access-key}") String access,
                                @Value("${marketplace.storage.secret-key}") String secret,
                                @Value("${marketplace.storage.region:us-east-1}") String region) {
            return S3Client.builder().endpointOverride(endpoint).region(Region.of(region)).forcePathStyle(true)
                    .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create(access, secret)))
                    .httpClientBuilder(UrlConnectionHttpClient.builder()
                            .proxyConfiguration(p -> p.useSystemPropertyValues(false).useEnvironmentVariablesValues(false))
                            .connectionTimeout(Duration.ofSeconds(2)).socketTimeout(Duration.ofSeconds(4)))
                    .overrideConfiguration(c -> c.apiCallTimeout(Duration.ofSeconds(6))
                            .retryStrategy(StandardRetryStrategy.builder().maxAttempts(1).build()))
                    .build();
        }
    }

    private final Optional<S3Client> client;
    private final String bucket;

    PhotoStore(Optional<S3Client> client, @Value("${marketplace.storage.bucket:}") String bucket) {
        this.client = client;
        this.bucket = bucket;
    }

    void requireConfigured() {
        if (client.isEmpty() || bucket.isBlank()) throw unavailable();
    }

    void put(String key, byte[] bytes) {
        var storage = client.orElseThrow(PhotoStore::unavailable);
        try {
            try {
                storage.putObject(b -> b.bucket(bucket).key(key).contentType("image/jpeg").ifNoneMatch("*"),
                        RequestBody.fromBytes(bytes));
            } catch (S3Exception conflict) {
                // A previous attempt may have written this object and lost the acknowledgement.
                if (conflict.statusCode() != 412) throw conflict;
            }
            try (var stored = storage.getObject(b -> b.bucket(bucket).key(key))) {
                if (!"image/jpeg".equals(stored.response().contentType())
                        || !Arrays.equals(bytes, stored.readNBytes(bytes.length + 1))) throw unavailable();
            }
        } catch (SdkException | IOException failure) {
            throw unavailable();
        }
    }

    static DataAccessResourceFailureException unavailable() {
        return new DataAccessResourceFailureException("Private photo storage unavailable.");
    }
}
