package org.example.paymentservice.integration.approval;

import com.github.tomakehurst.wiremock.client.WireMock;
import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import org.example.paymentservice.core.exception.ApprovalRequiredException;
import org.example.paymentservice.core.exception.VelocityLimitExceededException;
import org.example.paymentservice.dto.PaymentRequest;
import org.example.paymentservice.integration.base.AbstractIntegrationTest;
import org.example.paymentservice.model.Payment;
import org.example.paymentservice.model.PaymentType;
import org.example.paymentservice.service.PaymentService;
import org.example.paymentservice.service.approval.ApprovalReason;
import org.example.paymentservice.support.ExternalServices;
import org.example.paymentservice.support.SignedRequests;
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
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

/** With the limits of {@code application.properties}: 2,000 unapproved a day, 1,000 to a new receiver, 5,000 in all. */
@SpringBootTest
class ApprovalPolicyIntegrationTest extends AbstractIntegrationTest {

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
        wireMock.stubFor(WireMock.post("/mock-risk-engine/evaluate").willReturn(okJson(
                "{\"status\": \"APPROVED\", \"reason\": \"test\"}")));
        wireMock.stubFor(WireMock.post("/mock-bank/pay").willReturn(okJson("""
                {"transactionId": "3f8c2e4a-9b6d-4d91-8c7a-2f5b1e0d6a3f", "status": "APPROVED", "reasonCode": "SUCCESS"}
                """)));
    }

    @Test
    void newReceiver_needsAnApproval_howeverSmallTheAmount() {
        assertNeedsApproval(ApprovalReason.NEW_RECEIVER, () -> transfer("0.01", false));
        assertPaymentCount(0);

        transfer("0.01", true);
    }

    @Test
    void receiverIsKnown_onlyOnceATransferHasCompletedAndADayHasPassed() {
        Payment first = transfer("1", true);
        complete(first);
        assertNeedsApproval(ApprovalReason.NEW_RECEIVER, () -> transfer("1", false));

        makeOlder(first, Duration.ofHours(25));
        transfer("1", false);
    }

    @Test
    void splittingALargeAmount_doesNotHelp() {
        knowFriend();
        transfer("1999", false);

        assertNeedsApproval(ApprovalReason.LARGE_TOTAL, () -> transfer("1.0001", false));
        assertNeedsApproval(ApprovalReason.LARGE_TOTAL, () -> withdraw("1999", false));
        transfer("1", false);
    }

    @Test
    void approvedPayments_doNotUseUpWhatIsAllowedWithout() {
        knowFriend();
        transfer("2500", true);

        transfer("2000", false);
        assertNeedsApproval(ApprovalReason.LARGE_TOTAL, () -> transfer("0.01", false));
    }

    @Test
    void total_isRollingAndPerCurrency() {
        Payment yesterday = withdraw("2000", false);
        pay(PaymentType.WITHDRAWAL, null, "2000", "EUR", false);
        assertNeedsApproval(ApprovalReason.LARGE_TOTAL, () -> withdraw("1", false));

        makeOlder(yesterday, Duration.ofHours(25));
        withdraw("2000", false);
    }

    @Test
    void approval_doesNotLiftTheVelocityLimits() {
        assertThatThrownBy(() -> transfer("1000.01", true)).isInstanceOf(VelocityLimitExceededException.class);
        assertThatThrownBy(() -> withdraw("5000.01", true)).isInstanceOf(VelocityLimitExceededException.class);
        // Nobody should be asked to approve what is refused anyway
        assertThatThrownBy(() -> transfer("1000.01", false)).isInstanceOf(VelocityLimitExceededException.class);
    }

    @Test
    void deposits_neverNeedOne() {
        pay(PaymentType.DEPOSIT, null, "9000", "USD", false);
    }

    @Test
    void repeatedRequest_isAnsweredWithoutTheApproval() {
        PaymentRequest request = new PaymentRequest(
                friend, "key-1", PaymentType.TRANSFER, new BigDecimal("10"), "USD");
        Payment first = paymentService.processPayment(user, request, SignedRequests.any(), true);

        assertThat(paymentService.processPayment(user, request, SignedRequests.any(), false).getId())
                .isEqualTo(first.getId());
        assertThat(paymentService.processPayment(user, request, SignedRequests.any(), true).getId())
                .isEqualTo(first.getId());
        assertPaymentCount(1);
    }

    @Test
    void manyAtOnce_doNotGetAroundTheTotal() throws Exception {
        CountDownLatch start = new CountDownLatch(1);
        List<Future<?>> calls = new ArrayList<>();
        int succeeded = 0;

        try (ExecutorService pool = Executors.newFixedThreadPool(8)) {
            for (int i = 0; i < 8; i++) {
                calls.add(pool.submit(() -> {
                    start.await();
                    return withdraw("600", false);
                }));
            }
            start.countDown();

            for (Future<?> call : calls) {
                try {
                    call.get();
                    succeeded++;
                } catch (ExecutionException e) {
                    assertThat(e.getCause()).isInstanceOf(ApprovalRequiredException.class);
                }
            }
        }
        assertThat(succeeded).isEqualTo(3);
        assertPaymentCount(3);
    }

    private static void assertNeedsApproval(ApprovalReason reason, Runnable payment) {
        ApprovalRequiredException refusal = catchThrowableOfType(ApprovalRequiredException.class, payment::run);
        assertThat(refusal).isNotNull();
        assertThat(refusal.getReason()).isEqualTo(reason);
    }

    private void assertPaymentCount(int expected) {
        assertThat(jdbcTemplate.queryForObject("SELECT COUNT(*) FROM payments", Integer.class)).isEqualTo(expected);
    }

    private void knowFriend() {
        Payment earlier = transfer("1", true);
        complete(earlier);
        makeOlder(earlier, Duration.ofHours(25));
    }

    private void complete(Payment payment) {
        jdbcTemplate.update("UPDATE payments SET status = 'COMPLETED' WHERE id = ?", payment.getId());
    }

    private void makeOlder(Payment payment, Duration age) {
        jdbcTemplate.update("UPDATE payments SET created_at = created_at - make_interval(secs => ?) WHERE id = ?",
                age.toSeconds(), payment.getId());
    }

    private Payment transfer(String amount, boolean approved) {
        return pay(PaymentType.TRANSFER, friend, amount, "USD", approved);
    }

    private Payment withdraw(String amount, boolean approved) {
        return pay(PaymentType.WITHDRAWAL, null, amount, "USD", approved);
    }

    private Payment pay(PaymentType type, UUID receiver, String amount, String currency, boolean approved) {
        return paymentService.processPayment(user, new PaymentRequest(receiver, UUID.randomUUID().toString(), type,
                new BigDecimal(amount), currency), SignedRequests.any(), approved);
    }
}
