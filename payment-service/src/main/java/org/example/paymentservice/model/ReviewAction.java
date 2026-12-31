package org.example.paymentservice.model;

/** What an operator can decide about a payment in {@link PaymentStatus#MANUAL_REVIEW}. */
public enum ReviewAction {
    /** Go on by itself: recovery gets the payment back and starts counting from zero. */
    RETRY,
    /** Let it through. If the bank was silent, this says that the bank has confirmed moving the money. */
    APPROVE,
    /** End it. If the bank was silent, this says that the bank has confirmed not moving the money. */
    REJECT
}
