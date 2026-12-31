package org.example.paymentservice.service;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.example.paymentservice.model.PaymentSettledEvent;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

/**
 * Tells every instance that a payment has settled, because the instance that handled the ledger's answer is usually
 * not the one whose caller is waiting for it.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class PaymentSettledPublisher {

    public static final String CHANNEL = "payment:settled";

    private final StringRedisTemplate redisTemplate;

    /**
     * Only after the commit: a waiter reads the payment as soon as it is woken.
     *
     * <p>On its own thread, so that a slow Redis can't hold up the consumer of ledger results. A lost message only
     * costs the waiter time, since it reads the payment again when its wait ends.
     */
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void onSettled(PaymentSettledEvent event) {
        Thread.startVirtualThread(() -> {
            try {
                redisTemplate.convertAndSend(CHANNEL, event.paymentId().toString());
            } catch (RuntimeException e) {
                log.warn("Could not announce that payment {} has settled: {}", event.paymentId(), e.getMessage());
            }
        });
    }
}
