package org.example.paymentservice.integration.velocity;

import org.example.paymentservice.support.SignedRequests;
import com.github.tomakehurst.wiremock.client.WireMock;
import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import org.example.paymentservice.core.exception.VelocityLimitExceededException;
import org.example.paymentservice.dto.PaymentRequest;
import org.example.paymentservice.integration.base.AbstractIntegrationTest;
import org.example.paymentservice.model.Payment;
import org.example.paymentservice.model.PaymentStatus;
import org.example.paymentservice.model.PaymentType;
import org.example.paymentservice.service.PaymentService;
import org.example.paymentservice.service.velocity.VelocityLimit;
import org.example.paymentservice.support.ExternalServices;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

@SpringBootTest(properties = {
        "app.velocity.max-payments=3",
        "app.velocity.payments-window=10m",
        "app.velocity.max-amount=1000",
        "app.velocity.amount-window=24h",
        "app.velocity.new-receiver-max-amount=300",
        "app.velocity.new-receiver-period=24h"
})
class VelocityLimitIntegrationTest extends AbstractIntegrationTest {

    private final UUID user = UUID.randomUUID();
    private final UUID friend = UUID.randomUUID();

    @Autowired
    private PaymentService paymentService;
    @Autowired
    private JdbcTemplate jdbcTemplate;

    @RegisterExtension
    static WireMockExtension wireMock = WireMockExtension.newInstance()
            .options(wireMockConfig().port(ExternalServices.PORT))
            .build();

    @BeforeEach
    void setUp() {
        jdbcTemplate.execute("TRUNCATE TABLE outbox_events, payments CASCADE");
        stubRisk("APPROVED");
        wireMock.stubFor(WireMock.post("/mock-bank/pay").willReturn(okJson("""
                {"transactionId": "3f8c2e4a-9b6d-4d91-8c7a-2f5b1e0d6a3f", "status": "APPROVED", "reasonCode": "SUCCESS"}
                """)));
    }

    @Test
    void countLimit_refusesUntilTheWindowHasMovedOn() {
        transfer("1");
        withdraw("1");
        Payment third = transfer("1");

        assertRefused(VelocityLimit.PAYMENT_COUNT, () -> transfer("1"));
        assertPaymentCount(3);

        makeOlder(third, Duration.ofMinutes(11));
        transfer("1");
    }

    @Test
    void failedPaymentsCountAsAttempts_butNotAsMoney() {
        stubRisk("REJECTED");
        assertThat(transfer("300").getStatus()).isEqualTo(PaymentStatus.FAILED);
        assertThat(transfer("300").getStatus()).isEqualTo(PaymentStatus.FAILED);

        stubRisk("APPROVED");
        transfer("300");

        assertRefused(VelocityLimit.PAYMENT_COUNT, () -> transfer("1"));
    }

    @Test
    void depositsAreNeitherLimitedNorCounted() {
        for (int i = 0; i < 5; i++) {
            pay(user, PaymentType.DEPOSIT, null, UUID.randomUUID().toString(), "5000", "USD");
        }
        transfer("1");
    }

    @Test
    void amountLimit_isExactAndPerCurrency() {
        withdraw("999.9999");
        assertRefused(VelocityLimit.TOTAL_AMOUNT, () -> withdraw("0.0002"));
        withdraw("0.0001");
        pay(user, PaymentType.WITHDRAWAL, null, UUID.randomUUID().toString(), "1000", "EUR");
    }

    @Test
    void amountLimit_isRolling() {
        Payment yesterday = withdraw("1000");
        assertRefused(VelocityLimit.TOTAL_AMOUNT, () -> withdraw("1"));

        makeOlder(yesterday, Duration.ofHours(25));
        withdraw("1000");
    }

    @Test
    void newReceiver_mayGetOnlyALittle_untilAnOldTransferToThemHasCompleted() {
        Payment first = transfer("200");
        assertRefused(VelocityLimit.NEW_RECEIVER, () -> transfer("100.01"));

        // Old, but it never completed: that doesn't make the receiver known
        makeOlder(first, Duration.ofHours(25));
        assertRefused(VelocityLimit.NEW_RECEIVER, () -> transfer("100.01"));

        jdbcTemplate.update("UPDATE payments SET status = 'COMPLETED' WHERE id = ?", first.getId());
        transfer("1000");
    }

    @Test
    void repeatedRequest_isAnsweredEvenAtTheLimit_andARefusedKeyCanBeUsedLater() {
        Payment first = pay(user, PaymentType.TRANSFER, friend, "key-1", "1", "USD");
        transfer("1");
        transfer("1");

        assertThat(pay(user, PaymentType.TRANSFER, friend, "key-1", "1", "USD").getId()).isEqualTo(first.getId());
        assertRefused(VelocityLimit.PAYMENT_COUNT, () -> pay(user, PaymentType.TRANSFER, friend, "key-2", "1", "USD"));

        makeOlder(first, Duration.ofMinutes(11));
        pay(user, PaymentType.TRANSFER, friend, "key-2", "1", "USD");
    }

    @Test
    void limitsArePerUser() {
        for (int i = 0; i < 3; i++) {
            transfer("1");
        }
        pay(UUID.randomUUID(), PaymentType.TRANSFER, friend, "key-1", "1", "USD");
    }

    @Test
    void manyPaymentsAtOnce_doNotGetAroundTheLimit() throws Exception {
        assertThat(succeedingAtOnce(20, _ -> transfer("1"))).isEqualTo(3);
        assertPaymentCount(3);
    }

    @Test
    void identicalRequestsAtOnce_countOnce() throws Exception {
        assertThat(succeedingAtOnce(20, _ -> pay(user, PaymentType.TRANSFER, friend, "key-1", "1", "USD")))
                .isEqualTo(20);
        assertPaymentCount(1);
    }

    private interface Call {
        void run(int index);
    }

    /** Anything but a velocity refusal fails the test. */
    private static int succeedingAtOnce(int count, Call call) throws Exception {
        CountDownLatch start = new CountDownLatch(1);
        List<Future<?>> calls = new ArrayList<>();
        int succeeded = 0;

        try (ExecutorService pool = Executors.newFixedThreadPool(count)) {
            for (int i = 0; i < count; i++) {
                int index = i;
                calls.add(pool.submit(() -> {
                    start.await();
                    call.run(index);
                    return null;
                }));
            }
            start.countDown();

            for (Future<?> result : calls) {
                try {
                    result.get();
                    succeeded++;
                } catch (ExecutionException e) {
                    assertThat(e.getCause()).isInstanceOf(VelocityLimitExceededException.class);
                }
            }
        }
        return succeeded;
    }

    private static void assertRefused(VelocityLimit limit, Runnable payment) {
        VelocityLimitExceededException refusal =
                catchThrowableOfType(VelocityLimitExceededException.class, payment::run);
        assertThat(refusal).isNotNull();
        assertThat(refusal.getLimit()).isEqualTo(limit);
    }

    private void assertPaymentCount(int expected) {
        assertThat(jdbcTemplate.queryForObject("SELECT COUNT(*) FROM payments", Integer.class)).isEqualTo(expected);
    }

    private void makeOlder(Payment payment, Duration age) {
        jdbcTemplate.update("UPDATE payments SET created_at = created_at - make_interval(secs => ?) WHERE id = ?",
                age.toSeconds(), payment.getId());
    }

    private Payment transfer(String amount) {
        return pay(user, PaymentType.TRANSFER, friend, UUID.randomUUID().toString(), amount, "USD");
    }

    private Payment withdraw(String amount) {
        return pay(user, PaymentType.WITHDRAWAL, null, UUID.randomUUID().toString(), amount, "USD");
    }

    private Payment pay(UUID userId, PaymentType type, UUID receiver, String key, String amount, String currency) {
        return paymentService.processPayment(userId,
                new PaymentRequest(receiver, key, type, new BigDecimal(amount), currency), SignedRequests.any(), true);
    }

    private static void stubRisk(String status) {
        wireMock.stubFor(WireMock.post("/mock-risk-engine/evaluate").willReturn(okJson(
                "{\"status\": \"" + status + "\", \"reason\": \"test\"}")));
    }
}
