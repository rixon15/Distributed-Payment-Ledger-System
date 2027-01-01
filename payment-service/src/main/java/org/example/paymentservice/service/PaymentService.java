package org.example.paymentservice.service;

import org.example.paymentservice.dto.PaymentRequest;
import org.example.paymentservice.model.Payment;
import org.example.paymentservice.signature.SignedRequest;

import java.util.UUID;

/**
 * Orchestration contract for payment lifecycle processing and recovery.
 */
public interface PaymentService {

    /**
     * Processes a payment request once per user and idempotency key.
     *
     * @param signedRequest what the user signed, already verified. Saved with a new payment as evidence.
     * @param approved whether the user approved exactly this payment on authorization-service's page
     * @return the payment in its current state; for a repeated request the one created the first time
     * @throws org.example.paymentservice.core.exception.IdempotencyKeyReusedException if the key belongs to a
     * different request
     * @throws org.example.paymentservice.core.exception.VelocityLimitExceededException if the user has reached a limit
     * @throws org.example.paymentservice.core.exception.ApprovalRequiredException if the user must approve it first
     */
    Payment processPayment(UUID senderId, PaymentRequest request, SignedRequest signedRequest, boolean approved);

    /**
     * @throws org.example.paymentservice.core.exception.PaymentNotFoundException if there is no such payment, or it
     * belongs to someone else
     */
    Payment getPayment(UUID callerId, UUID paymentId);

    /**
     * Resumes processing for a previously stuck payment.
     */
    void resumeProcessing(UUID paymentId);
}
