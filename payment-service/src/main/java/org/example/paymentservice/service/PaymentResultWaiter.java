package org.example.paymentservice.service;

import lombok.RequiredArgsConstructor;
import org.example.paymentservice.core.exception.PaymentNotFoundException;
import org.example.paymentservice.model.Payment;
import org.example.paymentservice.repository.PaymentRepository;
import org.springframework.data.redis.connection.Message;
import org.springframework.data.redis.connection.MessageListener;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * Lets a caller wait until a payment has settled.
 *
 * <p>The message from {@link PaymentSettledPublisher} is only a wake-up call; the answer always comes from the
 * {@code payments} table. Redis Pub/Sub may lose messages, and then the caller gets the same answer, only later.
 */
@Component
@RequiredArgsConstructor
public class PaymentResultWaiter implements MessageListener {

    private final PaymentRepository paymentRepository;

    /** Several callers can wait for one payment: the original request and its retries. */
    private final Map<UUID, Set<CountDownLatch>> waiting = new ConcurrentHashMap<>();

    /**
     * Blocks for at most {@code maxWait}, without holding a database connection.
     *
     * @return the payment as it is now, settled or not
     */
    public Payment await(Payment payment, Duration maxWait) {
        if (payment.getStatus().isSettled() || !maxWait.isPositive()) {
            return payment;
        }

        UUID id = payment.getId();
        CountDownLatch settled = new CountDownLatch(1);
        register(id, settled);

        try {
            // Must come after registering: a payment that settles in between is seen here or wakes us, never neither
            Payment current = reload(id);
            if (current.getStatus().isSettled()) {
                return current;
            }

            settled.await(maxWait.toNanos(), TimeUnit.NANOSECONDS);
        } catch (InterruptedException _) {
            // The server is shutting down. The payment goes on without this caller.
            Thread.currentThread().interrupt();
            return payment;
        } finally {
            unregister(id, settled);
        }

        return reload(id);
    }

    @Override
    public void onMessage(Message message, byte[] pattern) {
        UUID id = UUID.fromString(new String(message.getBody(), StandardCharsets.UTF_8));

        waiting.computeIfPresent(id, (_, latches) -> {
            latches.forEach(CountDownLatch::countDown);
            return latches;
        });
    }

    // The sets are only touched inside compute, which locks the entry, so a plain HashSet is safe

    private void register(UUID id, CountDownLatch latch) {
        waiting.compute(id, (_, latches) -> {
            Set<CountDownLatch> all = latches == null ? new HashSet<>() : latches;
            all.add(latch);
            return all;
        });
    }

    private void unregister(UUID id, CountDownLatch latch) {
        waiting.computeIfPresent(id, (_, latches) -> {
            latches.remove(latch);
            return latches.isEmpty() ? null : latches;
        });
    }

    private Payment reload(UUID id) {
        return paymentRepository.findById(id).orElseThrow(() -> new PaymentNotFoundException(id));
    }
}
