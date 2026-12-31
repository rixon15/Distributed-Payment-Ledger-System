package org.example.paymentservice.service.recovery;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.example.paymentservice.model.Payment;
import org.example.paymentservice.model.PaymentStatus;
import org.example.paymentservice.model.ReviewReason;
import org.example.paymentservice.repository.PaymentRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;

/** Decides when an unfinished payment is tried again, and when to stop trying. */
@Slf4j
@Service
@RequiredArgsConstructor
public class PaymentRecovery {

    private final PaymentRepository paymentRepository;
    private final RecoveryProperties properties;

    /**
     * Claims payments that are due and marks them as RECOVERING. The next attempt is scheduled here already, so a
     * crash during this one counts as an attempt too and can't make us try without a pause.
     *
     * <p>Call it outside a transaction. The claim must be committed before the payments are processed, because that
     * uses its own transactions and would wait forever on the claimed rows.
     */
    @Transactional
    public List<UUID> claimDuePayments() {
        LocalDateTime now = LocalDateTime.now();

        List<Payment> due = paymentRepository.findDueForRecovery(
                now, now.minus(properties.firstDelay()), properties.batchSize());

        for (Payment payment : due) {
            int attempt = payment.getRecoveryAttempts() + 1;
            payment.setStatus(PaymentStatus.RECOVERING);
            payment.setRecoveryAttempts(attempt);
            payment.setNextRecoveryAt(now.plus(properties.delayAfter(attempt)));
        }
        paymentRepository.saveAll(due);

        return due.stream().map(Payment::getId).toList();
    }

    /**
     * Hands a payment to a person if it is still unfinished after enough time and enough attempts. It is never failed
     * here: the bank may have moved the money, and failing a withdrawal would give the user that money again.
     */
    @Transactional
    public void giveUpIfOverdue(UUID paymentId) {
        Payment payment = paymentRepository.findById(paymentId).orElseThrow();

        boolean unfinished = payment.getStatus() == PaymentStatus.PENDING
                || payment.getStatus() == PaymentStatus.RECOVERING;
        boolean overdue = payment.unfinishedSince().isBefore(LocalDateTime.now().minus(properties.giveUpAfter()));

        if (!unfinished || !overdue || payment.getRecoveryAttempts() < properties.minAttempts()) {
            return;
        }

        payment.sendToReview(
                payment.isBankStepStarted() ? ReviewReason.BANK_SILENT : ReviewReason.NO_PROGRESS,
                "No result after " + payment.getRecoveryAttempts() + " recovery attempts");
        paymentRepository.save(payment);

        log.error("ALERT: gave up on {} {} after {} attempts, it needs a manual review: {}", payment.getType(),
                paymentId, payment.getRecoveryAttempts(), payment.getReviewReason());
    }
}
