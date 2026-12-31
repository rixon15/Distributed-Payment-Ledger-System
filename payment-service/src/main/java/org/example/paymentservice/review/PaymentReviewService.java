package org.example.paymentservice.review;

import lombok.RequiredArgsConstructor;
import org.example.paymentservice.core.exception.PaymentNotFoundException;
import org.example.paymentservice.dto.event.TransactionStatus;
import org.example.paymentservice.model.*;
import org.example.paymentservice.repository.PaymentRepository;
import org.example.paymentservice.repository.PaymentReviewRepository;
import org.example.paymentservice.service.OutboxService;
import org.jspecify.annotations.Nullable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;

/**
 * Carries out an operator's decision about a payment under review. Every decision is stored together with its effect.
 *
 * <p>Never calls the bank. A payment that should go on is given back to recovery, which picks it up within a minute.
 */
@Service
@RequiredArgsConstructor
public class PaymentReviewService {

    private final PaymentRepository paymentRepository;
    private final PaymentReviewRepository reviewRepository;
    private final OutboxService outboxService;

    /**
     * @param operator      who decided
     * @param note          why
     * @param bankReference what proves the bank's answer. Needed to end a payment whose bank was silent.
     */
    public record Decision(ReviewAction action, String operator, String note, @Nullable String bankReference) {
    }

    @Transactional
    public Payment decide(UUID paymentId, Decision decision) {
        requireText(decision.operator(), "An operator name is required.");
        requireText(decision.note(), "A note with the reason for the decision is required.");

        Payment payment = paymentRepository.findById(paymentId)
                .orElseThrow(() -> new PaymentNotFoundException(paymentId));
        PaymentStatus before = payment.getStatus();
        ReviewReason reason = payment.getReviewReason();

        if (before != PaymentStatus.MANUAL_REVIEW) {
            throw new IllegalStateException("Payment is " + before + ", not under review.");
        }

        switch (reason) {
            case RISK -> decideRisk(payment, decision);
            case BANK_SILENT -> decideBankSilent(payment, decision);
            case NO_PROGRESS -> decideNoProgress(payment, decision);
            case LEDGER_REFUSED -> throw new IllegalStateException(
                    "The bank has moved the money and the ledger refused it. That needs a refund, which isn't built yet.");
        }

        payment.setReviewReason(null);
        reviewRepository.save(PaymentReview.builder()
                .paymentId(paymentId)
                .operator(decision.operator())
                .action(decision.action())
                .reason(reason)
                .note(decision.note())
                .bankReference(decision.bankReference())
                .statusBefore(before)
                .statusAfter(payment.getStatus())
                .createdAt(Instant.now())
                .build());

        return paymentRepository.save(payment);
    }

    @Transactional(readOnly = true)
    public List<Payment> waiting() {
        return paymentRepository.findByStatusOrderByCreatedAt(PaymentStatus.MANUAL_REVIEW);
    }

    /** Payments whose ledger answer is missing. Nothing can be decided about them, but someone should look. */
    @Transactional(readOnly = true)
    public List<Payment> withoutLedgerAnswer(LocalDateTime createdBefore) {
        return paymentRepository.findByStatusAndCreatedAtBeforeOrderByCreatedAt(PaymentStatus.AUTHORIZED, createdBefore);
    }

    @Transactional(readOnly = true)
    public Payment find(UUID paymentId) {
        return paymentRepository.findById(paymentId).orElseThrow(() -> new PaymentNotFoundException(paymentId));
    }

    @Transactional(readOnly = true)
    public List<PaymentReview> history(UUID paymentId) {
        return reviewRepository.findByPaymentIdOrderByCreatedAt(paymentId);
    }

    private void decideRisk(Payment payment, Decision decision) {
        switch (decision.action()) {
            case APPROVE -> {
                payment.setRiskCleared(true); // or recovery would ask the risk engine and end up here again
                giveBackToRecovery(payment);
            }
            case REJECT -> fail(payment, FailureReason.REFUSED);
            case RETRY -> throw new IllegalStateException("Risk screening flagged this payment: approve or reject it.");
        }
    }

    private void decideBankSilent(Payment payment, Decision decision) {
        if (decision.action() == ReviewAction.RETRY) {
            giveBackToRecovery(payment);
            return;
        }

        requireText(decision.bankReference(),
                "The bank may have moved the money. Ask it, and give its reference for the answer.");

        if (decision.action() == ReviewAction.REJECT) {
            fail(payment, FailureReason.DECLINED_BY_BANK);
            return;
        }

        payment.setStatus(PaymentStatus.AUTHORIZED);
        payment.setExternalTransactionId(decision.bankReference());
        outboxService.saveOutboxEvent(payment, TransactionStatus.POSTED, null);
    }

    private void decideNoProgress(Payment payment, Decision decision) {
        switch (decision.action()) {
            case RETRY -> giveBackToRecovery(payment);
            case REJECT -> fail(payment, FailureReason.REFUSED);
            case APPROVE -> throw new IllegalStateException("Nothing to approve, no money has moved: retry or reject it.");
        }
    }

    private static void giveBackToRecovery(Payment payment) {
        LocalDateTime now = LocalDateTime.now();
        payment.setStatus(PaymentStatus.PENDING);
        payment.setHandedBackAt(now);
        payment.setNextRecoveryAt(now);
        payment.setRecoveryAttempts(0);
    }

    /**
     * The ledger is told only if it was asked to reserve funds. If the reserve was refused, or its answer is still on
     * the way, that is fine: the ledger handles a user's events in order and releases nothing it didn't reserve.
     */
    private void fail(Payment payment, FailureReason reason) {
        payment.setStatus(PaymentStatus.FAILED);
        payment.setFailureReason(reason);

        if (payment.isReserveRequested()) {
            outboxService.saveOutboxEvent(payment, TransactionStatus.FAILED, "Rejected after a manual review");
        }
    }

    private static void requireText(@Nullable String value, String message) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(message);
        }
    }
}
