package org.example.paymentservice.unit.services;

import org.example.paymentservice.model.Payment;
import org.example.paymentservice.model.PaymentStatus;
import org.example.paymentservice.repository.PaymentRepository;
import org.example.paymentservice.service.PaymentResultWaiter;
import org.example.paymentservice.service.PaymentSettledPublisher;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.redis.connection.DefaultMessage;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Duration;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@Timeout(10)
class PaymentResultWaiterUnitTest {

    private static final Duration LONG = Duration.ofMinutes(1);
    private static final UUID ID = UUID.randomUUID();

    @Mock
    private PaymentRepository paymentRepository;

    @ParameterizedTest
    @EnumSource(value = PaymentStatus.class, names = {"COMPLETED", "FAILED", "REFUNDED", "MANUAL_REVIEW"})
    void settledPaymentIsReturnedAtOnce(PaymentStatus status) {
        Payment settled = payment(status);

        assertThat(waiter().await(settled, LONG)).isSameAs(settled);
        verifyNoInteractions(paymentRepository);
    }

    @Test
    void callerWhoDoesNotWantToWaitIsAnsweredAtOnce() {
        Payment pending = payment(PaymentStatus.AUTHORIZED);

        assertThat(waiter().await(pending, Duration.ZERO)).isSameAs(pending);
        assertThat(waiter().await(pending, Duration.ofMillis(-5))).isSameAs(pending);
        verifyNoInteractions(paymentRepository);
    }

    @Test
    void paymentThatSettledBeforeWeListenedIsNotWaitedFor() {
        PaymentResultWaiter waiter = waiter();
        Payment settled = payment(PaymentStatus.COMPLETED);
        when(paymentRepository.findById(ID)).thenReturn(Optional.of(settled));

        assertThat(waiter.await(payment(PaymentStatus.AUTHORIZED), LONG)).isSameAs(settled);
        assertNobodyIsWaiting(waiter);
    }

    @Test
    void messageThatArrivesDuringTheFirstLookIsNotMissed() {
        PaymentResultWaiter waiter = waiter();
        Payment pending = payment(PaymentStatus.AUTHORIZED);
        Payment settled = payment(PaymentStatus.COMPLETED);
        when(paymentRepository.findById(ID))
                .thenAnswer(_ -> {
                    announce(waiter, ID);
                    return Optional.of(pending); // read just before the other transaction committed
                })
                .thenReturn(Optional.of(settled));

        assertThat(waiter.await(pending, LONG)).isSameAs(settled);
        assertNobodyIsWaiting(waiter);
    }

    @Test
    void lostMessageOnlyCostsTime() {
        PaymentResultWaiter waiter = waiter();
        Payment pending = payment(PaymentStatus.AUTHORIZED);
        Payment settled = payment(PaymentStatus.COMPLETED);
        when(paymentRepository.findById(ID))
                .thenAnswer(_ -> {
                    announce(waiter, UUID.randomUUID()); // someone else's
                    return Optional.of(pending);
                })
                .thenReturn(Optional.of(settled));

        long start = System.nanoTime();
        assertThat(waiter.await(pending, Duration.ofMillis(300))).isSameAs(settled);
        assertThat(Duration.ofNanos(System.nanoTime() - start)).isGreaterThanOrEqualTo(Duration.ofMillis(300));
        assertNobodyIsWaiting(waiter);
    }

    private PaymentResultWaiter waiter() {
        return new PaymentResultWaiter(paymentRepository);
    }

    private static void announce(PaymentResultWaiter waiter, UUID id) {
        waiter.onMessage(new DefaultMessage(PaymentSettledPublisher.CHANNEL.getBytes(), id.toString().getBytes()), null);
    }

    private static void assertNobodyIsWaiting(PaymentResultWaiter waiter) {
        assertThat((Map<?, ?>) ReflectionTestUtils.getField(waiter, "waiting")).isEmpty();
    }

    private static Payment payment(PaymentStatus status) {
        return Payment.builder().id(ID).status(status).build();
    }
}
