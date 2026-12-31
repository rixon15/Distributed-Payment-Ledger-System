package org.example.paymentservice.model;

import java.util.UUID;

/**
 * Raised when a payment is saved in a state it won't leave by itself, see {@link PaymentStatus#isSettled()}.
 */
public record PaymentSettledEvent(UUID paymentId) {
}
