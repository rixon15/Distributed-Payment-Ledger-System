package org.example.gatewayservice.auth;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Base64;

/** base64url(SHA-256(token)), the form RFC 9449 defines for the DPoP {@code ath} claim. */
final class AccessTokenHash {

    private AccessTokenHash() {
    }

    static String of(String opaqueToken) {
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256").digest(opaqueToken.getBytes(StandardCharsets.UTF_8));

            return Base64.getUrlEncoder().withoutPadding().encodeToString(hash);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 not available", e);
        }
    }

}
