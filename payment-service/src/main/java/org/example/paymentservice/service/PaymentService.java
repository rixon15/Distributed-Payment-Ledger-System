package org.example.paymentservice.service;

import org.example.paymentservice.dto.PaymentRequest;
import org.example.paymentservice.model.Payment;

import java.util.List;
import java.util.UUID;

/**
 * Orchestration contract for payment lifecycle processing and recovery.
 */
public interface PaymentService {

    /**
     * Processes a payment request once per user and idempotency key.
     *
     * @return the payment in its current state; for a repeated request the one created the first time
     * @throws org.example.paymentservice.core.exception.IdempotencyKeyReusedException if the key belongs to a
     * different request
     * @throws org.example.paymentservice.core.exception.VelocityLimitExceededException if the user has reached a limit
     */
    Payment processPayment(UUID senderId, PaymentRequest request);

    /**
     * @throws org.example.paymentservice.core.exception.PaymentNotFoundException if there is no such payment, or it
     * belongs to someone else
     */
    Payment getPayment(UUID callerId, UUID paymentId);

    /**
     * Resumes processing for a previously stuck payment.
     */
    void resumeProcessing(UUID paymentId);

    /**
     * Claims a bounded set of stale payments for recovery. Call it outside a transaction, so that the claim is
     * committed before {@link #resumeProcessing} is called.
     */
    List<UUID> claimStuckPayments(int batchSize);
}
