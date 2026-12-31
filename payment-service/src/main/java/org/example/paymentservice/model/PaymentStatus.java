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
    /** Requires manual handling: flagged by risk screening, or refused by the ledger after the bank moved money. */
    MANUAL_REVIEW;

    /** Whether the payment stays in this state unless a person or a later refund changes it. */
    public boolean isSettled() {
        return switch (this) {
            case COMPLETED, FAILED, REFUNDED, MANUAL_REVIEW -> true;
            case PENDING, AUTHORIZED, RECOVERING -> false;
        };
    }
}

