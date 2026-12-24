package com.melbournemarketplace.app;

import com.melbournemarketplace.listing.ListingCards.Position;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.Signature;
import java.security.SignatureException;
import java.security.interfaces.RSAPrivateKey;
import java.security.interfaces.RSAPublicKey;
import java.time.Instant;
import java.util.Base64;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

@Component
final class ListingCursors {
    private static final Base64.Encoder ENCODE = Base64.getUrlEncoder().withoutPadding();
    private static final Base64.Decoder DECODE = Base64.getUrlDecoder();
    private final RSAPrivateKey signingKey;
    private final RSAPublicKey verificationKey;

    ListingCursors(@Value("${marketplace.auth.private-key}") RSAPrivateKey signingKey,
                   @Value("${marketplace.auth.public-key}") RSAPublicKey verificationKey) {
        this.signingKey = signingKey;
        this.verificationKey = verificationKey;
    }

    // The signed message has its own domain and cannot be interpreted as a bearer token.
    record Scope(UUID user, boolean favorites, String status) {
        byte[] message(String position) {
            var route = favorites ? "favorites" : "myListings";
            return ("listing-page-v1|" + route + "|" + user + "|" + status + "|" + position)
                    .getBytes(StandardCharsets.US_ASCII);
        }
    }

    String encode(Scope scope, Position last) {
        String position = last.time() + "/" + last.id();
        try {
            var signer = Signature.getInstance("SHA256withRSA");
            signer.initSign(signingKey);
            signer.update(scope.message(position));
            return ENCODE.encodeToString(position.getBytes(StandardCharsets.US_ASCII))
                    + "." + ENCODE.encodeToString(signer.sign());
        } catch (GeneralSecurityException failure) {
            throw new IllegalStateException("Cannot sign page cursor.", failure);
        }
    }

    Position decode(Scope scope, String cursor) {
        int separator = cursor.indexOf('.');
        if (separator < 1 || separator > 128 || cursor.length() > 2048) throw DraftRequest.malformed();
        try {
            var position = new String(decodePart(cursor.substring(0, separator)), StandardCharsets.US_ASCII);
            var verifier = Signature.getInstance("SHA256withRSA");
            verifier.initVerify(verificationKey);
            verifier.update(scope.message(position));
            if (!verifier.verify(decodePart(cursor.substring(separator + 1)))) throw DraftRequest.malformed();
            var fields = position.split("/");
            return new Position(Instant.parse(fields[0]), UUID.fromString(fields[1]));
        } catch (IllegalArgumentException | SignatureException invalid) {
            throw DraftRequest.malformed();
        } catch (GeneralSecurityException failure) {
            throw new IllegalStateException("Cannot verify page cursor.", failure);
        }
    }

    private static byte[] decodePart(String encoded) {
        byte[] bytes = DECODE.decode(encoded);
        if (!ENCODE.encodeToString(bytes).equals(encoded)) throw DraftRequest.malformed();
        return bytes;
    }
}
