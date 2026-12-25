package com.melbournemarketplace.app;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.melbournemarketplace.listing.Draft;
import io.netty.resolver.AddressResolver;
import io.netty.resolver.AddressResolverGroup;
import io.netty.resolver.InetSocketAddressResolver;
import io.netty.resolver.SimpleNameResolver;
import io.netty.util.concurrent.EventExecutor;
import io.netty.util.concurrent.Promise;
import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import org.redisson.Redisson;
import org.redisson.api.RScript;
import org.redisson.api.RedissonClient;
import org.redisson.client.RedisException;
import org.redisson.client.codec.StringCodec;
import org.redisson.config.Config;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** Public content only. The caller must independently verify live visibility and the current revision. */
@Component
final class ListingCache implements AutoCloseable {
    sealed interface Target { UUID listingId(); }

    record Revision(UUID listingId, long contentVersion, long readVersion) implements Target {
        Revision {
            Objects.requireNonNull(listingId);
            if (contentVersion <= 0 || readVersion <= 0) throw new IllegalArgumentException("Invalid listing revision");
        }
    }

    record AbsenceCheck(UUID listingId) implements Target {
        AbsenceCheck { Objects.requireNonNull(listingId); }
    }

    sealed interface Reply {}

    record Lease(Target target, UUID token) implements Reply {
        String owner() {
            long content = target instanceof Revision r ? r.contentVersion() : 0;
            return token + ":" + content + ":" + version(target);
        }
    }

    record Attributes(String appearance, String functionStatus, String functionNote,
                      List<String> deliveryModes, String brand, String model, Long originalPriceCents) {
        Attributes {
            deliveryModes = List.copyOf(deliveryModes);
            if (appearance == null || functionStatus == null || deliveryModes.isEmpty()
                    || (Set.of("PARTIAL", "NOT_WORKING").contains(functionStatus) && DraftRequest.blank(functionNote))) {
                throw new IllegalArgumentException("Incomplete listing attributes");
            }
        }
    }

    record Content(Revision revision, String title, String description, UUID categoryId,
                   UUID suburbId, String priceMode, long priceCents, Attributes attributes) implements Reply {
        Content(Revision revision, String title, String description, UUID categoryId,
                UUID suburbId, String priceMode, long priceCents) {
            this(revision, title, description, categoryId, suburbId, priceMode, priceCents, null);
        }

        static Content from(Revision revision, Draft draft) {
            var attributes = new Attributes(draft.appearance(), draft.functionStatus(), draft.functionNote(),
                    draft.deliveryModes(), draft.brand(), draft.model(), draft.originalPriceCents());
            return new Content(revision, draft.title(), draft.description(), draft.categoryId(), draft.suburbId(),
                    draft.priceMode(), draft.priceCents(), attributes);
        }

        Draft draft() {
            return new Draft(title, description, categoryId, suburbId, priceMode, priceCents,
                    attributes.appearance(), attributes.functionStatus(), attributes.functionNote(),
                    attributes.deliveryModes(), attributes.brand(), attributes.model(), attributes.originalPriceCents(),
                    List.of());
        }

        Content {
            Objects.requireNonNull(revision);
            Objects.requireNonNull(categoryId);
            Objects.requireNonNull(suburbId);
            if (title.isBlank() || description.isBlank() || !Set.of("FIXED", "FREE", "NEGOTIABLE").contains(priceMode)
                    || priceCents < 0 || priceCents > 9_007_199_254_740_991L || priceMode.equals("FREE") != (priceCents == 0)) {
                throw new IllegalArgumentException("Invalid public listing content");
            }
        }
    }

    enum Result implements Reply {
        MISS, BUSY, STALE, ABSENT, DISABLED, UNAVAILABLE, STORED, LOST, ADVANCED, UNCHANGED, RELEASED
    }

    private static final JsonMapper JSON = JsonMapper.builder()
            .enable(DeserializationFeature.FAIL_ON_MISSING_CREATOR_PROPERTIES,
                    DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES,
                    DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .disable(DeserializationFeature.ACCEPT_FLOAT_AS_INT).build();

    private final RedissonClient client;
    private final SeparateHosts samePort;
    private final String script;

    ListingCache(@Value("${marketplace.listings.cache.redis-address:}") String address,
                 @Value("${marketplace.listings.cache.redis-password:}") String password,
                 @Value("${marketplace.auth.redis-address}") String auth,
                 @Value("${marketplace.listings.cache.timeout:300ms}") Duration timeout) throws IOException {
        script = new ClassPathResource("cache/listing.lua").getContentAsString(StandardCharsets.UTF_8);
        if (address.isBlank()) {
            client = null;
            samePort = null;
            return;
        }
        var endpoint = URI.create(address);
        var authEndpoint = URI.create(auth);
        if (endpoint.getHost() == null || endpoint.getPort() < 1 || endpoint.getPort() > 65535
                || !Set.of("redis", "rediss").contains(endpoint.getScheme())) {
            throw new IllegalArgumentException("Invalid listing Redis endpoint");
        }
        long ms = timeout.toMillis();
        if (ms < 1 || ms > 1000) throw new IllegalArgumentException("Cache timeout must be 1 to 1000 milliseconds");
        // Keep the optional client private so it cannot participate in authentication bean selection.
        var config = new Config().setLazyInitialization(true).setThreads(2).setNettyThreads(2);
        var server = config.useSingleServer().setAddress(address).setConnectTimeout((int) ms)
                .setTimeout((int) ms).setRetryAttempts(0).setConnectionMinimumIdleSize(1).setConnectionPoolSize(8);
        if (!password.isEmpty()) server.setPassword(password);
        if (endpoint.getPort() == authEndpoint.getPort()) {
            samePort = new SeparateHosts(endpoint.getHost(), authEndpoint.getHost());
            config.setAddressResolverGroupFactory((udp, tcp, provider) -> samePort);
            server.setDnsMonitoringInterval(-1);
        } else {
            samePort = null;
        }
        client = Redisson.create(config);
    }

    boolean enabled() {
        return client != null;
    }

    Reply read(Target target) {
        return decode(target, execute(target.listingId(), "read", version(target), "", "", 0));
    }

    Reply begin(Target target) {
        var lease = new Lease(target, UUID.randomUUID());
        var raw = execute(target.listingId(), "begin", version(target), lease.owner(), "", 0);
        var reply = decode(target, raw);
        if (reply == Result.MISS) return lease;
        if (raw.startsWith("value:")) release(lease);
        return reply;
    }

    Result fill(Lease lease, Content content) {
        if (!lease.target().equals(content.revision())) throw new IllegalArgumentException("Revision mismatch");
        return store(lease, encode(content), ThreadLocalRandom.current().nextInt(4000, 6001));
    }

    /** Only after a definitive missing row. Release the lease instead on denial or a failed load. */
    Result confirmMissing(Lease lease) {
        if (!(lease.target() instanceof AbsenceCheck)) throw new IllegalArgumentException("Expected absence probe");
        return store(lease, "absent:" + lease.target().listingId(), 500);
    }

    private Result store(Lease lease, String body, int ttl) {
        var target = lease.target();
        return Result.valueOf(execute(target.listingId(), "fill", version(target), lease.owner(), body, ttl));
    }

    Result release(Lease lease) {
        var target = lease.target();
        return Result.valueOf(execute(target.listingId(), "release", version(target), lease.owner(), "", 0));
    }

    Result invalidate(UUID listingId, long readVersion) {
        if (readVersion <= 0) throw new IllegalArgumentException("Invalid read version");
        return Result.valueOf(execute(listingId, "invalidate", Long.toString(readVersion), "", "", 0));
    }

    private static String version(Target target) {
        return target instanceof Revision r ? Long.toString(r.readVersion()) : "0";
    }

    private static String encode(Content value) {
        try {
            return JSON.writeValueAsString(value);
        } catch (JsonProcessingException failure) {
            throw new IllegalStateException("Cannot encode public listing content", failure);
        }
    }

    private static Reply decode(Target target, String raw) {
        if (!raw.startsWith("value:")) return Result.valueOf(raw);
        var body = raw.substring(6);
        if (target instanceof AbsenceCheck) {
            return body.equals("absent:" + target.listingId()) ? Result.ABSENT : Result.MISS;
        }
        try {
            var content = JSON.readValue(body, Content.class);
            if (content != null && content.attributes() != null) {
                // Use the same enum, money and normalization rules as the public fields on input.
                var draft = content.draft();
                ObjectNode fields = JSON.valueToTree(draft);
                fields.removeNulls();
                if (!DraftRequest.parse(fields).equals(draft)) return Result.MISS;
            }
            // Reject coercions, duplicate fields and unexpected wire shapes from an untrusted cache.
            if (content != null && target.equals(content.revision()) && body.equals(encode(content))) return content;
        } catch (JsonProcessingException | ResponseStatusException malformed) {
            return Result.MISS;
        }
        return Result.MISS;
    }

    private String execute(UUID id, String operation, String version, String owner, String payload, int ttl) {
        if (client == null) return Result.DISABLED.name();
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("Listing cache operations must run outside business transactions");
        }
        if (client.isShutdown() || (samePort != null && !samePort.ready())) return Result.UNAVAILABLE.name();
        try {
            return client.getScript(StringCodec.INSTANCE).eval(RScript.Mode.READ_WRITE, script, RScript.ReturnType.VALUE,
                    List.of("v1:listing:public:" + id), operation, version, owner, payload, Integer.toString(ttl));
        } catch (RedisException unavailable) {
            return Result.UNAVAILABLE.name();
        }
    }

    // Use the verified addresses for the lifetime of this client. A second, independent lookup
    // by the driver could select an address that was never checked against the auth service.
    private static final class SeparateHosts extends AddressResolverGroup<InetSocketAddress> {
        private final String listing;
        private final String auth;
        private volatile List<InetAddress> verified;
        private long nextCheck;

        SeparateHosts(String listing, String auth) {
            this.listing = listing;
            this.auth = auth;
            if (listing.equalsIgnoreCase(auth)) {
                throw new IllegalArgumentException("Use a separate Redis server for public listings");
            }
            verified = resolve(true);
        }

        // Unknown DNS leaves the client dormant. A known alias at startup is a configuration error.
        private List<InetAddress> resolve(boolean startup) {
            try {
                var addresses = List.of(InetAddress.getAllByName(listing));
                if (Collections.disjoint(addresses, List.of(InetAddress.getAllByName(auth)))) return addresses;
                if (startup) throw new IllegalArgumentException("Use a separate Redis server for public listings");
                return List.of();
            } catch (UnknownHostException unavailable) {
                return List.of();
            } finally {
                nextCheck = System.nanoTime() + TimeUnit.SECONDS.toNanos(1);
            }
        }

        boolean ready() {
            if (!verified.isEmpty()) return true;
            synchronized (this) {
                if (verified.isEmpty() && System.nanoTime() - nextCheck >= 0) verified = resolve(false);
                return !verified.isEmpty();
            }
        }

        @Override
        protected AddressResolver<InetSocketAddress> newResolver(EventExecutor executor) {
            return new InetSocketAddressResolver(executor, new SimpleNameResolver<InetAddress>(executor) {
                @Override
                protected void doResolve(String host, Promise<InetAddress> result) {
                    result.setSuccess(verified.getFirst());
                }

                @Override
                protected void doResolveAll(String host, Promise<List<InetAddress>> result) {
                    result.setSuccess(verified);
                }
            });
        }
    }

    @Override
    @PreDestroy
    public void close() {
        if (client != null) client.shutdown(0, 1, TimeUnit.SECONDS);
    }
}
