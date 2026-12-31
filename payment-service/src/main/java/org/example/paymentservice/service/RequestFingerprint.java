package org.example.paymentservice.service;

import org.example.paymentservice.dto.PaymentRequest;

import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

/**
 * Tells a repeated request from a different one sent with the same idempotency key.
 *
 * <p>Covers every field that says what to do, in one normal form, so {@code 10.0} and {@code 10.00} are the same
 * request.
 */
public final class RequestFingerprint {

    private RequestFingerprint() {
    }

    public static String of(PaymentRequest request) {
        // No field can contain the separator, so two different requests can't produce the same text
        String canonical = String.join("|",
                request.type().name(),
                String.valueOf(request.receiverId()),
                request.amount().setScale(4, RoundingMode.UNNECESSARY).toPlainString(),
                request.currency());

        try {
            byte[] hash = MessageDigest.getInstance("SHA-256").digest(canonical.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hash);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("Every JVM must provide SHA-256", e);
        }
    }
}
