package org.example.paymentservice.integration.resilience;

import org.example.paymentservice.support.SignedRequests;
import com.github.tomakehurst.wiremock.client.WireMock;
import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import org.example.paymentservice.dto.PaymentRequest;
import org.example.paymentservice.integration.base.AbstractIntegrationTest;
import org.example.paymentservice.model.PaymentStatus;
import org.example.paymentservice.model.PaymentType;
import org.example.paymentservice.service.PaymentService;
import org.example.paymentservice.support.ExternalServices;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.UUID;

import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest
class PaymentResilienceIntegrationTest extends AbstractIntegrationTest {

    private static final Duration WAIT_TIMEOUT = Duration.ofSeconds(10);

    @Autowired
    private PaymentService paymentService;
    @Autowired
    private JdbcTemplate jdbcTemplate;

    @RegisterExtension
    static WireMockExtension wireMock = WireMockExtension.newInstance()
            .options(wireMockConfig().port(ExternalServices.PORT))
            .build();

    @BeforeEach
    void resetState() {
        jdbcTemplate.execute("TRUNCATE TABLE outbox_events, payments CASCADE");

        // default healthy stubs
        stubRiskApproved();
        stubBankApproved();
    }

    @Test
    void riskEngineRejects_requestAccepted_paymentFails_andLedgerIsNotTold() throws Exception {
        wireMock.stubFor(WireMock.post("/mock-risk-engine/evaluate")
                .willReturn(WireMock.aResponse()
                        .withHeader("Content-Type", "application/json")
                        .withStatus(200)
                        .withBody(
                                """
                                         {
                                            "status": "REJECTED",
                                            "reason": "High risk of fraud detected"
                                         }
                                        """
                        )));

        String key = "risk-reject-" + UUID.randomUUID();
        UUID senderId = UUID.randomUUID();

        paymentService.processPayment(senderId, transferRequest(key), SignedRequests.any(), true);

        awaitPaymentStatusByIdempotencyKey(key, "FAILED", WAIT_TIMEOUT);
        assertOutboxCountBySenderAndType(senderId, PaymentType.TRANSFER, 0);
    }

    @Test
    void riskEngineTimeout_requestAccepted_paymentFails_andLedgerIsNotTold() throws Exception {
        wireMock.stubFor(WireMock.post("/mock-risk-engine/evaluate")
                .willReturn(WireMock.aResponse()
                        .withFixedDelay(6000)
                        .withStatus(500)));

        String key = "risk-timeout-" + UUID.randomUUID();
        UUID senderId = UUID.randomUUID();

        paymentService.processPayment(senderId, transferRequest(key), SignedRequests.any(), true);

        awaitPaymentStatusByIdempotencyKey(key, "FAILED", WAIT_TIMEOUT);
        assertOutboxCountBySenderAndType(senderId, PaymentType.TRANSFER, 0);
    }

    @Test
    void riskEngine5xx_requestAccepted_PaymentFails_andLedgerIsNotTold() throws Exception {
        wireMock.stubFor(WireMock.post("/mock-risk-engine/evaluate")
                .willReturn(WireMock.aResponse()
                        .withStatus(500)
                        .withBody("risk-engine-down")));

        String key = "risk-5xx-" + UUID.randomUUID();
        UUID senderId = UUID.randomUUID();

        paymentService.processPayment(senderId, transferRequest(key), SignedRequests.any(), true);

        awaitPaymentStatusByIdempotencyKey(key, "FAILED", WAIT_TIMEOUT);
        assertOutboxCountBySenderAndType(senderId, PaymentType.TRANSFER, 0);
    }

    @Test
    void riskEngineMalformedJson_requestAccepted_paymentFails_andLedgerIsNotTold() throws Exception {
        wireMock.stubFor(WireMock.post("/mock-risk-engine/evaluate")
                .willReturn(WireMock.aResponse()
                        .withHeader("Content-Type", "application/json")
                        .withStatus(200)
                        .withBody("{ invalid-json")));

        String key = "risk-invalid-json-" + UUID.randomUUID();
        UUID senderId = UUID.randomUUID();

        paymentService.processPayment(senderId, transferRequest(key), SignedRequests.any(), true);

        awaitPaymentStatusByIdempotencyKey(key, "FAILED", WAIT_TIMEOUT);
        assertOutboxCountBySenderAndType(senderId, PaymentType.TRANSFER, 0);
    }

    @Test
    void bankApi5xx_requestAccepted_paymentStaysPending_andLedgerIsNotTold() throws Exception {
        wireMock.stubFor(WireMock.post("/mock-bank/pay")
                .willReturn(WireMock.aResponse()
                        .withStatus(500)
                        .withBody("bank-down")));

        String key = "bank-5xx-" + UUID.randomUUID();
        UUID senderId = UUID.randomUUID();

        paymentService.processPayment(senderId, depositRequest(key), SignedRequests.any(), true);

        awaitPaymentStatusByIdempotencyKey(key, "PENDING", WAIT_TIMEOUT);
        assertOutboxCountBySenderAndType(senderId, PaymentType.DEPOSIT, 0);
    }

    @Test
    void bankApiTimeout_requestAccepted_paymentStaysPending_andLedgerIsNotTold() throws Exception {
        wireMock.stubFor(WireMock.post("/mock-bank/pay")
                .willReturn(WireMock.aResponse()
                        .withFixedDelay(4000)
                        .withStatus(500)));

        String key = "bank-timeout-" + UUID.randomUUID();
        UUID senderId = UUID.randomUUID();

        paymentService.processPayment(senderId, depositRequest(key), SignedRequests.any(), true);

        awaitPaymentStatusByIdempotencyKey(key, "PENDING", WAIT_TIMEOUT);
        assertOutboxCountBySenderAndType(senderId, PaymentType.DEPOSIT, 0);
    }

    @Test
    void transientRiskFailure_thenRetryWithSameIdempotencyKey_returnsTheFailedPayment() throws Exception {
        String key = "retry-after-failure-" + UUID.randomUUID();
        UUID senderID = UUID.randomUUID();

        wireMock.stubFor(WireMock.post("/mock-risk-engine/evaluate")
                .willReturn(WireMock.aResponse()
                        .withFixedDelay(6000)
                        .withStatus(200)));

        PaymentRequest request = transferRequest(key);
        paymentService.processPayment(senderID, request, SignedRequests.any(), true);

        awaitPaymentStatusByIdempotencyKey(key, "FAILED", WAIT_TIMEOUT);

        stubRiskApproved();

        assertThat(paymentService.processPayment(senderID, request, SignedRequests.any(), true).getStatus()).isEqualTo(PaymentStatus.FAILED);

        Integer count = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM payments WHERE idempotency_key = ?",
                Integer.class,
                key
        );

        assertThat(count).isEqualTo(1);
    }

    // Change withdrawalRequest to depositRequest
    private PaymentRequest depositRequest(String idempotencyKey) {
        return new PaymentRequest(
                null,
                idempotencyKey,
                PaymentType.DEPOSIT,
                new BigDecimal("10.0000"),
                "USD"
        );
    }

    private void stubRiskApproved() {
        wireMock.stubFor(WireMock.post("/mock-risk-engine/evaluate")
                .willReturn(WireMock.aResponse()
                        .withHeader("Content-Type", "application/json")
                        .withStatus(200)
                        .withBody("""
                                {
                                    "status": "APPROVED",
                                    "reason": "OK"
                                }
                                """)));
    }

    private void stubBankApproved() {
        wireMock.stubFor(WireMock.post("/mock-bank/pay")
                .willReturn(WireMock.aResponse()
                        .withHeader("Content-Type", "application/json")
                        .withStatus(200)
                        .withBody("""
                                {
                                    "transactionID":"%s",
                                    "status":"APPROVED",
                                    "reason":"SUCCESS"
                                }
                                """.formatted(UUID.randomUUID()))));
    }

    private PaymentRequest transferRequest(String idempotencyKey) {
        return new PaymentRequest(
                UUID.randomUUID(),
                idempotencyKey,
                PaymentType.TRANSFER,
                new BigDecimal("10.0000"),
                "USD"
        );
    }

}
