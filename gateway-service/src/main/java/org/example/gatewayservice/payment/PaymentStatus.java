package org.example.gatewayservice.payment;

/**
 * A payment's status as clients see it. Internal steps are all {@code PENDING}, manual review included: telling a
 * fraudster that a payment was flagged would help them.
 */
public enum PaymentStatus {
    PENDING,
    COMPLETED,
    FAILED,
    REFUNDED;

    static PaymentStatus of(org.example.grpc.payment.PaymentStatus status) {
        return switch (status) {
            case PENDING, AUTHORIZED, MANUAL_REVIEW -> PENDING;
            case COMPLETED -> COMPLETED;
            case FAILED -> FAILED;
            case REFUNDED -> REFUNDED;
            case PAYMENT_STATUS_UNSPECIFIED, UNRECOGNIZED ->
                    throw new IllegalStateException("payment-service sent an unknown payment status");
        };
    }
}
