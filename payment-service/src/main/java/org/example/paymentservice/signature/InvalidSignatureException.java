package org.example.paymentservice.signature;

/** The message is shown to the client, so it says which rule was broken but repeats nothing from the request. */
public class InvalidSignatureException extends RuntimeException {
    public InvalidSignatureException(String message) {
        super(message);
    }
}
