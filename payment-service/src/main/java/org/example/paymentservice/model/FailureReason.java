package org.example.paymentservice.model;

/**
 * Why a payment failed, as far as the user may know. The full reason is in {@code Payment.errorMessage}, which is
 * never sent out.
 */
public enum FailureReason {
    INSUFFICIENT_FUNDS,
    DECLINED_BY_BANK,
    /** Any other refusal, including by risk screening. */
    REFUSED
}
