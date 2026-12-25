package com.melbournemarketplace.app;

import com.melbournemarketplace.app.EmailDispatch.Verdict;
import java.util.List;
import java.util.UUID;

/** Transport boundary. The drain authorizes each attempt before submission. */
public interface EmailReceiver {
    record Envelope(String key, int attempt, UUID recipient, String node, Long generation, List<UUID> members) {
        public Envelope {
            members = List.copyOf(members);
        }
    }

    record Observation(Envelope envelope, Verdict verdict, UUID reference) {}

    Observation submit(Envelope envelope);
    List<Observation> lookup(String key, int attempt);
}
