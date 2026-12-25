package com.melbournemarketplace.app;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.melbournemarketplace.common.CommandReceipts;
import com.melbournemarketplace.common.CommandReceipts.Key;
import com.melbournemarketplace.common.CommandReceipts.Receipt;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import org.springframework.stereotype.Component;

@Component
final class CommandClaims {
    private final CommandReceipts receipts;

    CommandClaims(CommandReceipts receipts) {
        this.receipts = receipts;
    }

    record Grant(UUID token, Receipt completed) {}

    static final class Conflict extends RuntimeException {
        final String code;
        final boolean retryable;

        Conflict(String code, String message, boolean retryable) {
            super(message);
            this.code = code;
            this.retryable = retryable;
        }
    }

    static String digest(ObjectMapper json, List<?> parts) {
        try {
            byte[] bytes = json.writeValueAsBytes(parts);
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (JsonProcessingException | NoSuchAlgorithmException failure) {
            throw new IllegalStateException(failure);
        }
    }

    static Conflict busy() {
        return new Conflict("REQUEST_IN_PROGRESS", "Retry the same request later.", true);
    }

    // The caller owns the short transaction, including any initial resource registration.
    Grant acquire(Key key, String hash) {
        var token = UUID.randomUUID();
        // Read the committed lease without waiting on a running business transaction.
        var found = receipts.find(key);
        if (found.isEmpty()) {
            if (receipts.insert(key, hash, token) == 1) return new Grant(token, null);
            found = receipts.find(key);
        }
        var row = found.orElseThrow(CommandClaims::busy);
        if (!hash.equals(row.requestHash())) {
            throw new Conflict("IDEMPOTENCY_KEY_REUSED", "Use a new key for a different request.", false);
        }
        if (row.status().equals("COMPLETED")) {
            return new Grant(null, row);
        }
        // Expiry is not permission to wait behind a transaction that is still writing.
        if (row.leaseUntil().isAfter(receipts.now()) || receipts.tryLock(key).isEmpty()) throw busy();
        if (receipts.reclaim(key, hash, token) != 1) throw busy();
        return new Grant(token, null);
    }

    void verify(Key key, String hash, UUID token) {
        var row = receipts.lock(key).orElseThrow(CommandClaims::busy);
        if (!"IN_PROGRESS".equals(row.status()) || !row.claimToken().equals(token)
                || !hash.equals(row.requestHash()) || !row.leaseUntil().isAfter(receipts.now())) throw busy();
    }
}
