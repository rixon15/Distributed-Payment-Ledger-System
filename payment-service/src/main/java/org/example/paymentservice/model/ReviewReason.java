package org.example.paymentservice.model;

/** Why a payment waits for a person. Decides what that person can do, see {@code PaymentReviewService}. */
public enum ReviewReason {
    /** Risk screening wants a second opinion. The bank has not been asked for anything. */
    RISK,
    /** The bank was asked to move money and never clearly answered. It may have done so. */
    BANK_SILENT,
    /** Never got as far as the bank, for example because the ledger didn't answer a reserve. */
    NO_PROGRESS,
    /** The bank has moved the money, but the ledger refused to post it. Needs a refund, which doesn't exist yet. */
    LEDGER_REFUSED
}
