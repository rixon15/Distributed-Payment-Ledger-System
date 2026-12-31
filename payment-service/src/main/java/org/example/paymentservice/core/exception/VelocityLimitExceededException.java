package org.example.paymentservice.core.exception;

import lombok.Getter;
import org.example.paymentservice.service.velocity.VelocityLimit;

/**
 * Refused before anything was saved, so the same idempotency key may be used again later.
 */
@Getter
public class VelocityLimitExceededException extends RuntimeException {

    private final VelocityLimit limit;

    public VelocityLimitExceededException(VelocityLimit limit) {
        super(limit.getMessage());
        this.limit = limit;
    }
}
