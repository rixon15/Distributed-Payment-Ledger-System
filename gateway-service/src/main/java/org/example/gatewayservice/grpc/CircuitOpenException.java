package org.example.gatewayservice.grpc;

import io.grpc.Status;

import java.time.Duration;
import java.util.OptionalLong;

/**
 * The cause inside the {@code UNAVAILABLE} status of a call that was refused by an open circuit breaker. It tells
 * such a call, which never left the gateway, from one the service itself answered with {@code UNAVAILABLE}.
 */
public class CircuitOpenException extends RuntimeException {

    private final Duration retryAfter;

    CircuitOpenException(String service, Duration retryAfter) {
        // No stack trace: an open breaker refuses many calls, and the place is always the same
        super("Circuit breaker for " + service + " is open", null, false, false);
        this.retryAfter = retryAfter;
    }

    /** Seconds for a {@code Retry-After} header, or empty if no breaker refused the call. */
    public static OptionalLong retryAfterSeconds(Status status) {
        return status.getCause() instanceof CircuitOpenException e
                ? OptionalLong.of(e.retryAfter.toSeconds())
                : OptionalLong.empty();
    }
}
