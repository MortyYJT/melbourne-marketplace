package com.melbournemarketplace.app;

import java.io.IOException;
import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Arrays;
import java.util.Optional;
import java.util.UUID;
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
import software.amazon.awssdk.services.s3.S3Configuration;
import software.amazon.awssdk.services.s3.model.S3Exception;
import software.amazon.awssdk.services.s3.presigner.S3Presigner;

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

        @Bean(destroyMethod = "close")
        S3Presigner privateReads(S3Client client,
                @Value("${marketplace.storage.public-endpoint:${marketplace.storage.endpoint}}") URI publicEndpoint) {
            var config = client.serviceClientConfiguration();
            return S3Presigner.builder().region(config.region()).credentialsProvider(config.credentialsProvider())
                    .endpointOverride(publicEndpoint)
                    .serviceConfiguration(S3Configuration.builder().pathStyleAccessEnabled(true).build())
                    .disableS3ExpressSessionAuth(true).build();
        }
    }

    private final Optional<S3Presigner> signer;
    private final Duration lifetime;
    private final Optional<S3Client> client;
    private final String bucket;

    PhotoStore(Optional<S3Client> client, Optional<S3Presigner> signer,
               @Value("${marketplace.storage.bucket:}") String bucket,
               @Value("${marketplace.storage.signed-url-ttl:5m}") Duration lifetime) {
        if (lifetime.getSeconds() < 1 || lifetime.getNano() != 0 || lifetime.compareTo(Duration.ofDays(7)) > 0) {
            throw new IllegalArgumentException("Use whole seconds within the S3 signature lifetime.");
        }
        this.signer = signer;
        this.lifetime = lifetime;
        this.client = client;
        this.bucket = bucket;
    }

    void requireConfigured() {
        if (client.isEmpty() || bucket.isBlank()) throw unavailable();
    }

    record Image(UUID photoId, String url, Instant expiresAt) {}

    // Signing uses the same explicit static credentials as upload and makes no storage request.
    Image sign(UUID photo, String key) {
        requireConfigured();
        var presigner = signer.orElseThrow(PhotoStore::unavailable);
        try {
            var signed = presigner.presignGetObject(b -> b.signatureDuration(lifetime)
                    .getObjectRequest(r -> r.bucket(bucket).key(key)));
            return new Image(photo, signed.url().toExternalForm(), signed.expiration().truncatedTo(ChronoUnit.SECONDS));
        } catch (SdkException | IllegalArgumentException failure) {
            throw unavailable();
        }
    }

    void delete(String key) {
        try {
            client.orElseThrow(PhotoStore::unavailable).deleteObject(b -> b.bucket(bucket).key(key));
        } catch (SdkException failure) {
            throw unavailable();
        }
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
