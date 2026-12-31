package org.example.paymentservice.core.exception;

import java.util.UUID;

public class PaymentNotFoundException extends RuntimeException {
    public PaymentNotFoundException(UUID paymentId) {
        super("Cannot find payment with id: " + paymentId);
    }
}
