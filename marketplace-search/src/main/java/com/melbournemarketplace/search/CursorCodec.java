package com.melbournemarketplace.search;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.melbournemarketplace.common.BusinessException;
import com.melbournemarketplace.common.ErrorCode;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.security.*;
import java.time.Instant;
import java.util.*;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

@Component
class CursorCodec {
    record Cursor(String engine, String pit, long expires, String query, List<JsonNode> after) {}

    private final ObjectMapper json;
    private final byte[] key;

    CursorCodec(ObjectMapper json, @Value("${marketplace.search.cursor-key:}") String configured) {
        this.json = json;
        key = configured.isEmpty() ? new byte[32] : Base64.getDecoder().decode(configured);
        if (configured.isEmpty()) new SecureRandom().nextBytes(key);
        if (key.length < 32)
            throw new IllegalArgumentException("Cursor key must contain at least 32 bytes");
    }

    String hash(SearchQuery query) {
        try {
            return HexFormat.of()
                    .formatHex(
                            MessageDigest.getInstance("SHA-256")
                                    .digest(json.writeValueAsBytes(query.withoutCursor())));
        } catch (java.io.IOException | NoSuchAlgorithmException exception) {
            throw new IllegalStateException(exception);
        }
    }

    private byte[] sign(byte[] bytes) {
        try {
            var mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key, "HmacSHA256"));
            return mac.doFinal(bytes);
        } catch (GeneralSecurityException exception) {
            throw new IllegalStateException(exception);
        }
    }

    String encode(Cursor value) {
        try {
            byte[] bytes = json.writeValueAsBytes(value);
            var encoder = Base64.getUrlEncoder().withoutPadding();
            return encoder.encodeToString(bytes) + "." + encoder.encodeToString(sign(bytes));
        } catch (java.io.IOException exception) {
            throw new IllegalStateException(exception);
        }
    }

    Cursor decode(SearchQuery query, String engine) {
        try {
            String[] parts = query.cursor().split("\\.", -1);
            if (parts.length != 2) throw new IllegalArgumentException();
            byte[] bytes = Base64.getUrlDecoder().decode(parts[0]);
            if (!MessageDigest.isEqual(sign(bytes), Base64.getUrlDecoder().decode(parts[1])))
                throw new IllegalArgumentException();
            var cursor = json.readValue(bytes, Cursor.class);
            if (!cursor.engine().equals(engine)
                    || !cursor.query().equals(hash(query))
                    || cursor.expires() <= Instant.now().toEpochMilli())
                throw new IllegalArgumentException();
            return cursor;
        } catch (java.io.IOException | IllegalArgumentException exception) {
            throw new BusinessException(
                    ErrorCode.VALIDATION_FAILED,
                    "Invalid, expired or mismatched cursor; restart search.");
        }
    }
}
