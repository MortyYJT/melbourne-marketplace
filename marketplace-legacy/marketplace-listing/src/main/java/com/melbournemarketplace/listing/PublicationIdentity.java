package com.melbournemarketplace.listing;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.UUID;

final class PublicationIdentity {
    private static final UUID NAMESPACE = UUID.fromString("6b983135-41db-5b88-b703-9ce75c346e63");
    private PublicationIdentity() {}
    static UUID commandId(UUID listing, String operation, UUID key) {
        var namespace = ByteBuffer.allocate(16).putLong(NAMESPACE.getMostSignificantBits()).putLong(NAMESPACE.getLeastSignificantBits());
        var digest = digest("SHA-1");
        digest.update(namespace.array());
        byte[] hash = digest.digest((listing + ":" + operation + ":" + key).getBytes(StandardCharsets.UTF_8));
        hash[6] = (byte) ((hash[6] & 0x0f) | 0x50);
        hash[8] = (byte) ((hash[8] & 0x3f) | 0x80);
        var bytes = ByteBuffer.wrap(hash);
        return new UUID(bytes.getLong(), bytes.getLong());
    }
    static String hash(UUID listing, long contentVersion) {
        return HexFormat.of().formatHex(digest("SHA-256").digest((listing + ":" + contentVersion).getBytes(StandardCharsets.UTF_8)));
    }
    private static MessageDigest digest(String algorithm) {
        try { return MessageDigest.getInstance(algorithm); }
        catch (NoSuchAlgorithmException exception) { throw new IllegalStateException("Required JDK digest is unavailable", exception); }
    }
}
