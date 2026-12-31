package org.example.paymentservice.core.exception;

/**
 * The user has already used this idempotency key for a different request.
 */
public class IdempotencyKeyReusedException extends RuntimeException {
    public IdempotencyKeyReusedException() {
        super("Idempotency key was already used for a different request");
    }
}
