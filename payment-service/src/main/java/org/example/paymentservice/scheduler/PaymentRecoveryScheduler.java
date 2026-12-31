package org.example.paymentservice.scheduler;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.example.paymentservice.service.PaymentService;
import org.example.paymentservice.service.recovery.PaymentRecovery;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Periodic recovery worker for unfinished payments. {@link PaymentRecovery} decides which are due.
 */
@Component
@Slf4j
@RequiredArgsConstructor
public class PaymentRecoveryScheduler {

    private final PaymentService paymentService;
    private final PaymentRecovery paymentRecovery;

    /**
     * Works through everything that is due, one batch after the other. Within a batch payments run in parallel:
     * after an outage there may be thousands, and each can take seconds if the bank is still slow.
     *
     * <p>Ends because claiming a payment moves its next attempt into the future. Deliberately not transactional, see
     * {@link PaymentRecovery#claimDuePayments}.
     */
    @Scheduled(fixedDelayString = "${app.recovery.interval}")
    public void recoverStuckPayment() {
        List<UUID> batch;

        while (!(batch = paymentRecovery.claimDuePayments()).isEmpty()) {
            log.info("Recovering {} stuck payments", batch.size());

            // Closing the executor waits for the whole batch
            try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
                batch.forEach(paymentId -> executor.execute(() -> recover(paymentId)));
            }
        }
    }

    private void recover(UUID paymentId) {
        try {
            paymentService.resumeProcessing(paymentId);
        } catch (Exception e) {
            log.error("Failed to recover payment: {}", paymentId, e);
        }

        try {
            paymentRecovery.giveUpIfOverdue(paymentId);
        } catch (Exception e) {
            log.error("Could not check whether to give up on payment {}, the next attempt will", paymentId, e);
        }
    }
}
