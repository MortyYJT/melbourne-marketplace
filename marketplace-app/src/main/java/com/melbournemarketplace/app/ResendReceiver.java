package com.melbournemarketplace.app;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.melbournemarketplace.app.EmailDispatch.Verdict;
import com.melbournemarketplace.user.UserAccounts;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Condition;
import org.springframework.context.annotation.ConditionContext;
import org.springframework.context.annotation.Conditional;
import org.springframework.core.type.AnnotatedTypeMetadata;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnProperty(name = "marketplace.email.drain.enabled", havingValue = "true")
@Conditional(ResendReceiver.Configured.class)
final class ResendReceiver implements EmailReceiver {
    static final class Configured implements Condition {
        @Override
        public boolean matches(ConditionContext context, AnnotatedTypeMetadata metadata) {
            var env = context.getEnvironment();
            return "resend".equals(env.getProperty("marketplace.email.provider", "resend"))
                    && !env.getProperty("marketplace.email.token", "").isBlank()
                    && !env.getProperty("marketplace.email.from", "").isBlank();
        }
    }

    private final HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
    private final UserAccounts users;
    private final ObjectMapper json;
    private final String token;
    private final String from;
    private final String origin;

    ResendReceiver(UserAccounts users, ObjectMapper json, @Value("${marketplace.email.token}") String token,
                   @Value("${marketplace.email.from}") String from, @Value("${marketplace.auth.origin}") String origin) {
        this.users = users;
        this.json = json;
        this.token = token;
        this.from = from;
        this.origin = origin;
    }

    @Override
    public Observation submit(Envelope envelope) {
        String to = users.account(envelope.recipient()).orElseThrow().email();
        String summary = NotificationView.summary(envelope.node());
        String text = summary + "\nUpdates: " + envelope.members().size()
                + "\nSign in to check the latest status: " + origin + "/#notifications";
        try {
            var body = json.writeValueAsBytes(Map.of("from", from, "to", List.of(to),
                    "subject", "Melbourne Marketplace | " + summary, "text", text));
            var request = HttpRequest.newBuilder(URI.create("https://api.resend.com/emails"))
                    .timeout(Duration.ofSeconds(8))
                    .header("Authorization", "Bearer " + token)
                    .header("Content-Type", "application/json")
                    .header("Idempotency-Key", envelope.key())
                    .POST(HttpRequest.BodyPublishers.ofByteArray(body)).build();
            var response = client.send(request, HttpResponse.BodyHandlers.ofByteArray());
            return switch (response.statusCode()) {
                case 200, 201 -> new Observation(envelope, Verdict.ACCEPTED,
                        UUID.fromString(json.readTree(response.body()).path("id").asText()));
                case 429 -> new Observation(envelope, Verdict.TRANSIENT_REFUSAL, null);
                case 400, 401, 403, 422 -> new Observation(envelope, Verdict.PERMANENT_REFUSAL, null);
                default -> new Observation(envelope, Verdict.UNCERTAIN, null);
            };
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return new Observation(envelope, Verdict.UNCERTAIN, null);
        } catch (IOException | IllegalArgumentException uncertain) {
            return new Observation(envelope, Verdict.UNCERTAIN, null);
        }
    }

    @Override
    public List<Observation> lookup(String key, int attempt) {
        // Resend needs a provider ID to retrieve a message. Never resubmit an ambiguous handoff.
        return List.of();
    }
}
