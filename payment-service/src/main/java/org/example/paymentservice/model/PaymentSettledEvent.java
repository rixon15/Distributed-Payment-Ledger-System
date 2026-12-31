package org.example.paymentservice.model;

import java.util.UUID;

/**
 * Raised when a payment is saved in its final state, see {@link PaymentStatus#isSettled()}.
 */
public record PaymentSettledEvent(UUID paymentId) {
}
