package com.melbournemarketplace.app;

import static org.assertj.core.api.Assertions.assertThat;

import com.melbournemarketplace.app.EmailDispatch.Verdict;
import com.melbournemarketplace.app.EmailReceiver.Envelope;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.transaction.support.TransactionSynchronizationManager;

@DirtiesContext
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "spring.flyway.schemas=email_drain",
        "spring.datasource.hikari.connection-init-sql=SET search_path TO email_drain",
        "spring.datasource.hikari.maximum-pool-size=4",
        "marketplace.email.drain.enabled=true",
        "marketplace.email.drain.interval=40ms",
        "marketplace.email.drain.page-size=1",
        "marketplace.email.lease=1s"
})
class EmailDrainTests extends DraftHttpSupport {
    @TestConfiguration
    static class ReceiverConfig {
        @Bean
        Recorder recorder(JdbcTemplate jdbc) {
            return new Recorder(jdbc);
        }
    }

    static final class Recorder implements EmailReceiver {
        final List<Envelope> calls = new CopyOnWriteArrayList<>();
        final JdbcTemplate jdbc;
        volatile String lost;
        volatile String mismatch;

        Recorder(JdbcTemplate jdbc) {
            this.jdbc = jdbc;
            jdbc.execute("""
                    CREATE TABLE test_receipts (
                        delivery_key text PRIMARY KEY, attempt int, recipient uuid, node text,
                        member uuid, ref uuid DEFAULT gen_random_uuid()
                    )
                    """);
        }

        public Observation submit(Envelope envelope) {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            calls.add(envelope);
            assertThat(envelope.members()).hasSize(1);
            jdbc.update("""
                    INSERT INTO test_receipts(delivery_key,attempt,recipient,node,member)
                    VALUES (?,?,?,?,?) ON CONFLICT DO NOTHING
                    """, envelope.key(), envelope.attempt(), envelope.recipient(), envelope.node(),
                    envelope.members().getFirst());
            if (envelope.key().equals(lost)) throw new IllegalStateException("Reply lost");
            return lookup(envelope.key(), envelope.attempt()).getFirst();
        }

        private Observation wrong(Envelope e) {
            var other = new Envelope(e.key(), e.attempt(), UUID.randomUUID(), e.node(), e.generation(), e.members());
            return new Observation(other, Verdict.ACCEPTED, UUID.randomUUID());
        }

        public List<Observation> lookup(String key, int attempt) {
            return jdbc.query("SELECT * FROM test_receipts WHERE delivery_key=? AND attempt=?", (rs, row) -> {
                var envelope = new Envelope(key, attempt, rs.getObject("recipient", UUID.class), rs.getString("node"),
                        null, List.of(rs.getObject("member", UUID.class)));
                if (key.equals(mismatch)) return wrong(envelope);
                return new Observation(envelope, Verdict.ACCEPTED, rs.getObject("ref", UUID.class));
            }, key, attempt);
        }
    }

    @Autowired Recorder recorder;

    private void enqueue(UUID id) {
        jdbc.update("""
                WITH notice AS (
                    INSERT INTO notifications(id,user_id,event_id,subject_id,business_key,type,payload)
                    VALUES (?,?,gen_random_uuid(),gen_random_uuid(),?,'N08','{}') RETURNING id
                ) INSERT INTO email_deliveries(id,notification_id,status,next_attempt_at)
                SELECT gen_random_uuid(),id,'PENDING',clock_timestamp() FROM notice
                """, id, owner, id.toString());
    }

    private void await(UUID id, String expected) throws InterruptedException {
        for (int i = 0; i < 100; i++) {
            if (expected.equals(jdbc.queryForObject("SELECT status FROM email_deliveries WHERE notification_id=?",
                    String.class, id))) return;
            Thread.sleep(40);
        }
        throw new AssertionError("Automatic delivery did not reach " + expected);
    }

    @Test
    void independentProofRecoversTheOriginalAfterALostReply() throws Exception {
        var notice = UUID.randomUUID();
        recorder.lost = notice.toString();
        enqueue(notice);
        await(notice, "SENT");
        assertThat(recorder.calls.stream().filter(e -> e.key().equals(notice.toString())).toList())
                .containsExactly(new Envelope(notice.toString(), 1, owner, "N08", null, List.of(notice)));
    }

    @Test
    void aMisroutedObservationCannotConfirmTheEnvelopeOrBlockTheFollowingKey() throws Exception {
        var wrong = UUID.randomUUID();
        recorder.mismatch = wrong.toString();
        enqueue(wrong);
        var next = UUID.randomUUID();
        enqueue(next);
        await(next, "SENT");
        await(wrong, "UNKNOWN");
        for (int i = 0; i < 120; i++) {
            if ("LOOKUP_EXHAUSTED".equals(jdbc.queryForObject(
                    "SELECT last_error FROM email_deliveries WHERE notification_id=?", String.class, wrong))) break;
            Thread.sleep(50);
        }
        assertThat(jdbc.queryForObject("SELECT last_error FROM email_deliveries WHERE notification_id=?",
                String.class, wrong)).isEqualTo("LOOKUP_EXHAUSTED");
        assertThat(recorder.calls.stream().filter(e -> e.key().equals(wrong.toString())).count()).isOne();
        assertThat(jdbc.queryForObject("SELECT provider_id FROM email_deliveries WHERE notification_id=?",
                String.class, wrong)).isNull();
    }
}
