package org.example.paymentservice.listener;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.example.paymentservice.core.exception.PaymentNotFoundException;
import org.example.paymentservice.model.FailureReason;
import org.example.paymentservice.model.Payment;
import org.example.paymentservice.model.PaymentStatus;
import org.example.paymentservice.model.ReviewReason;
import org.example.paymentservice.repository.PaymentRepository;
import org.example.paymentservice.service.strategy.WithdrawStrategy;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.UUID;

/**
 * Consumes ledger results and moves the payment they belong to into its next state.
 *
 * <ul>
 *   <li>{@code WITHDRAWAL_RESERVE}: posted means the funds are held, so the bank may pay out. Rejected fails the
 *   payment without touching the bank.</li>
 *   <li>Internal movements: posted completes the payment, rejected fails it.</li>
 *   <li>{@code DEPOSIT} and {@code WITHDRAWAL_SETTLE}: posted completes the payment. Rejected needs a person, because
 *   the bank has already moved the money.</li>
 * </ul>
 */
@Component
@Slf4j
@RequiredArgsConstructor
public class LedgerEventListener {

    private final PaymentRepository paymentRepository;
    private final WithdrawStrategy withdrawStrategy;
    private final ObjectMapper objectMapper = new ObjectMapper();

    /**
     * Handles messages from {@code transaction.response}. Results are delivered at least once, so one that no longer
     * fits the payment's state is skipped. One that can never be processed is discarded; any other failure is thrown
     * and retried until it works (see {@code KafkaConfig}), because a lost result leaves a payment unfinished.
     */
    @KafkaListener(topics = "transaction.response", groupId = "payment-group")
    public void onLedgerResponse(String message) {
        try {
            JsonNode eventNode = objectMapper.readTree(message);

            if (eventNode.isString()) {
                eventNode = objectMapper.readTree(eventNode.asString());
            }

            String type = eventNode.path("type").asString("");
            String status = eventNode.path("status").asString("");
            String reason = eventNode.path("reasonCode").asString("UNKNOWN");
            String refIdStr = eventNode.path("referenceId").asString("");

            boolean posted = "POSTED".equals(status);
            boolean rejected = status.startsWith("REJECTED_");

            // Never guess: treating an unknown status as success would pay out money
            if (refIdStr.isBlank() || !(posted || rejected)) {
                log.warn("Discarding invalid message: missing referenceId or unexpected status. Payload: {}", message);
                return;
            }

            UUID paymentId = UUID.fromString(refIdStr);

            switch (type) {
                case "WITHDRAWAL_RESERVE" -> onReserve(paymentId, posted, reason);
                case "TRANSFER", "PAYMENT", "REFUND" -> onFinalResult(paymentId, posted, PaymentStatus.FAILED, reason);
                case "DEPOSIT", "WITHDRAWAL_SETTLE" ->
                        onFinalResult(paymentId, posted, PaymentStatus.MANUAL_REVIEW, reason);
                case "WITHDRAWAL_RELEASE" -> {
                    if (rejected) {
                        log.error("Ledger refused to release the funds of withdrawal {}: {}", paymentId, reason);
                    }
                }
                default -> log.debug("Ignoring ledger result of type {}", type);
            }
        } catch (IllegalArgumentException | JacksonException _) {
            log.error("Discarding message with invalid JSON or UUID format. Payload: {}", message);
        } catch (PaymentNotFoundException e) {
            // The payment is committed together with the event the ledger answers, so it can't still be on its way
            log.error("Discarding ledger result for an unknown payment. Payload: {}", message, e);
        } catch (Exception e) {
            log.error("System error processing ledger response", e);
            throw new RuntimeException("Failed to process ledger response", e);
        }
    }

    private void onReserve(UUID paymentId, boolean posted, String reason) {
        Payment payment = find(paymentId);

        if (!awaitsReserve(payment)) {
            log.info("Payment {} is already in status {}. Skipping reserve result", paymentId, payment.getStatus());
            return;
        }

        if (!posted) {
            // Nothing was reserved, so the ledger has nothing to release and is not told
            // Also ends a review, since there is nothing left to decide.
            reject(payment, PaymentStatus.FAILED, reason);
            return;
        }

        // Committed before the bank is called, so that recovery knows to continue there if we crash
        payment.setBankStepStarted(true);

        if (payment.getReviewReason() == ReviewReason.RISK) {
            // Remembered, because the ledger won't say it twice. If an operator approves, recovery goes to the bank.
            paymentRepository.save(payment);
            return;
        }

        // This answer is what a payment without progress was waiting for
        payment.setStatus(PaymentStatus.PENDING);
        payment.setReviewReason(null);
        payment = paymentRepository.save(payment);

        log.info("Ledger confirmed WITHDRAWAL_RESERVE. Calling bank for payment: {}", paymentId);
        withdrawStrategy.reconcilePaymentWithBank(payment);
    }

    /** Under review only if the bank wasn't asked yet: a repeated result must not send a payment to the bank again. */
    private static boolean awaitsReserve(Payment payment) {
        return switch (payment.getStatus()) {
            case PENDING, RECOVERING -> true;
            case MANUAL_REVIEW -> payment.getReviewReason() == ReviewReason.RISK
                    || payment.getReviewReason() == ReviewReason.NO_PROGRESS;
            case AUTHORIZED, FAILED, COMPLETED, REFUNDED -> false;
        };
    }

    private void onFinalResult(UUID paymentId, boolean posted, PaymentStatus whenRejected, String reason) {
        Payment payment = find(paymentId);

        if (payment.getStatus() != PaymentStatus.AUTHORIZED) {
            log.info("Payment {} is already in status {}. Skipping ledger result", paymentId, payment.getStatus());
            return;
        }

        if (!posted) {
            reject(payment, whenRejected, reason);
            return;
        }

        payment.setStatus(PaymentStatus.COMPLETED);
        paymentRepository.save(payment);
    }

    private void reject(Payment payment, PaymentStatus status, String reason) {
        log.warn("Ledger rejected payment {}: {}. Moving it to {}", payment.getId(), reason, status);
        String details = "Ledger rejected: " + reason;

        if (status == PaymentStatus.MANUAL_REVIEW) {
            payment.sendToReview(ReviewReason.LEDGER_REFUSED, details);
        } else {
            payment.setStatus(status);
            payment.setReviewReason(null);
            payment.setFailureReason("NSF".equals(reason) ? FailureReason.INSUFFICIENT_FUNDS : FailureReason.REFUSED);
            payment.setErrorMessage(details);
        }
        paymentRepository.save(payment);
    }

    private Payment find(UUID paymentId) {
        return paymentRepository.findById(paymentId).orElseThrow(() -> new PaymentNotFoundException(paymentId));
    }
}
