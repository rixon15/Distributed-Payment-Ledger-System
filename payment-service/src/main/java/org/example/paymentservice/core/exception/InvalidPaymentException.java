package org.example.paymentservice.core.exception;

/** The payment asked for makes no sense. The message is shown to the client. */
public class InvalidPaymentException extends RuntimeException {
    public InvalidPaymentException(String message) {
        super(message);
    }
}
