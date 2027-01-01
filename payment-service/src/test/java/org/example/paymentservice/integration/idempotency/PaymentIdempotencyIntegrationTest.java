package org.example.paymentservice.integration.idempotency;

import org.example.paymentservice.support.SignedRequests;
import com.github.tomakehurst.wiremock.client.WireMock;
import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import org.example.paymentservice.core.exception.IdempotencyKeyReusedException;
import org.example.paymentservice.dto.PaymentRequest;
import org.example.paymentservice.integration.base.AbstractIntegrationTest;
import org.example.paymentservice.model.Payment;
import org.example.paymentservice.model.PaymentType;
import org.example.paymentservice.service.PaymentService;
import org.example.paymentservice.support.ExternalServices;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@SpringBootTest
class PaymentIdempotencyIntegrationTest extends AbstractIntegrationTest {

    private static final UUID RECEIVER = UUID.randomUUID();

    @Autowired
    private PaymentService paymentService;
    @Autowired
    private JdbcTemplate jdbcTemplate;

    @RegisterExtension
    static WireMockExtension wireMockServer = WireMockExtension.newInstance()
            .options(wireMockConfig().port(ExternalServices.PORT))
            .build();

    @BeforeEach
    void resetState() {
        jdbcTemplate.execute("TRUNCATE TABLE outbox_events, payments CASCADE");

        wireMockServer.stubFor(WireMock.post(WireMock.urlEqualTo("/mock-risk-engine/evaluate"))
                .willReturn(WireMock.aResponse()
                        .withHeader("Content-Type", "application/json")
                        .withStatus(200)
                        .withBody("""
                                {
                                  "status": "APPROVED",
                                  "reason": "Risk score is within acceptable limits"
                                }
                                """)));

        wireMockServer.stubFor(WireMock.post(WireMock.urlEqualTo("/mock-bank/pay"))
                .willReturn(WireMock.aResponse()
                        .withHeader("Content-Type", "application/json")
                        .withStatus(200)
                        .withBody("""
                                {
                                  "transactionId": "3f8c2e4a-9b6d-4d91-8c7a-2f5b1e0d6a3f",
                                  "status": "APPROVED",
                                  "reason": "SUCCESS"
                                }
                                """)));
    }

    @Test
    void repeatedRequest_returnsTheSamePayment() {
        UUID senderId = UUID.randomUUID();
        PaymentRequest request = transfer("key-1", "10.0000");

        Payment first = paymentService.processPayment(senderId, request, SignedRequests.any(), true);
        Payment second = paymentService.processPayment(senderId, request, SignedRequests.any(), true);

        assertThat(second.getId()).isEqualTo(first.getId());
        assertOutboxCount(1);
    }

    @Test
    void sameAmountWrittenDifferently_isTheSameRequest() {
        UUID senderId = UUID.randomUUID();

        Payment first = paymentService.processPayment(senderId, transfer("key-1", "10.0"), SignedRequests.any(), true);
        Payment second = paymentService.processPayment(senderId, transfer("key-1", "10.00"), SignedRequests.any(), true);

        assertThat(second.getId()).isEqualTo(first.getId());
        assertOutboxCount(1);
    }

    static Stream<PaymentRequest> requestsThatDifferInOneField() {
        return Stream.of(
                new PaymentRequest(UUID.randomUUID(), "key-1", PaymentType.TRANSFER, new BigDecimal("10.0000"), "USD"),
                new PaymentRequest(null, "key-1", PaymentType.DEPOSIT, new BigDecimal("10.0000"), "USD"),
                new PaymentRequest(RECEIVER, "key-1", PaymentType.TRANSFER, new BigDecimal("10.0001"), "USD"),
                new PaymentRequest(RECEIVER, "key-1", PaymentType.TRANSFER, new BigDecimal("10.0000"), "EUR")
        );
    }

    @ParameterizedTest
    @MethodSource("requestsThatDifferInOneField")
    void keyReusedForADifferentRequest_isRefused(PaymentRequest different) {
        UUID senderId = UUID.randomUUID();
        paymentService.processPayment(senderId, transfer("key-1", "10.0000"), SignedRequests.any(), true);

        assertThatThrownBy(() -> paymentService.processPayment(senderId, different, SignedRequests.any(), true))
                .isInstanceOf(IdempotencyKeyReusedException.class);

        assertPaymentCount(1);
        assertOutboxCount(1);
    }

    @Test
    void anotherUsersKey_isNoObstacle() {
        PaymentRequest request = transfer("key-1", "10.0000");

        Payment first = paymentService.processPayment(UUID.randomUUID(), request, SignedRequests.any(), true);
        Payment second = paymentService.processPayment(UUID.randomUUID(), request, SignedRequests.any(), true);

        assertThat(second.getId()).isNotEqualTo(first.getId());
        assertOutboxCount(2);
    }

    @Test
    void fiftyIdenticalRequestsAtOnce_createOnePaymentAndAllReturnIt() throws Exception {
        UUID senderId = UUID.randomUUID();
        PaymentRequest request = transfer("key-1", "10.0000");
        CountDownLatch start = new CountDownLatch(1);
        List<Future<Payment>> answers = new ArrayList<>();

        try (ExecutorService pool = Executors.newFixedThreadPool(50)) {
            for (int i = 0; i < 50; i++) {
                answers.add(pool.submit(() -> {
                    start.await();
                    return paymentService.processPayment(senderId, request, SignedRequests.any(), true);
                }));
            }
            start.countDown();

            Set<UUID> ids = new HashSet<>();
            for (Future<Payment> answer : answers) {
                ids.add(answer.get(15, TimeUnit.SECONDS).getId());
            }
            assertThat(ids).hasSize(1);
        }

        assertPaymentCount(1);
        assertOutboxCount(1);
        wireMockServer.verify(1, WireMock.postRequestedFor(WireMock.urlEqualTo("/mock-risk-engine/evaluate")));
    }

    private void assertPaymentCount(int expected) {
        assertThat(jdbcTemplate.queryForObject("SELECT COUNT(*) FROM payments", Integer.class)).isEqualTo(expected);
    }

    private static PaymentRequest transfer(String key, String amount) {
        return new PaymentRequest(RECEIVER, key, PaymentType.TRANSFER, new BigDecimal(amount), "USD");
    }
}
