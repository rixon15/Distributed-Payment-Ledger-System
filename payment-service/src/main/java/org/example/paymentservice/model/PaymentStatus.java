package org.example.paymentservice.model;

/**
 * Lifecycle status of a payment record inside payment-service.
 */
public enum PaymentStatus {
    /** Initial or in-progress state awaiting downstream completion. */
    PENDING,
    /** Authorized by payment-side checks and/or bank confirmation. */
    AUTHORIZED,
    /** Final failure state. */
    FAILED,
    /** The ledger has posted the payment to Postgres. End state. */
    COMPLETED,
    /** Temporarily claimed by recovery worker. */
    RECOVERING,
    /** Completed as a refund operation. */
    REFUNDED,
    /** Waits for an operator, see {@link ReviewReason}. */
    MANUAL_REVIEW;

    /**
     * Whether the payment has ended. {@code MANUAL_REVIEW} has not, and callers must not be able to tell it from any
     * other unfinished payment: it would warn a fraudster. That includes how long they wait for an answer.
     */
    public boolean isSettled() {
        return switch (this) {
            case COMPLETED, FAILED, REFUNDED -> true;
            case PENDING, AUTHORIZED, RECOVERING, MANUAL_REVIEW -> false;
        };
    }
}

