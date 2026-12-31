package org.example.paymentservice.integration.ledgerresult;

import com.github.tomakehurst.wiremock.client.WireMock;
import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import org.awaitility.Awaitility;
import org.example.paymentservice.integration.base.AbstractIntegrationTest;
import org.example.paymentservice.model.CurrencyType;
import org.example.paymentservice.model.Payment;
import org.example.paymentservice.model.PaymentStatus;
import org.example.paymentservice.model.PaymentType;
import org.example.paymentservice.repository.PaymentRepository;
import org.example.paymentservice.scheduler.PaymentRecoveryScheduler;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.kafka.core.KafkaTemplate;
import tools.jackson.databind.ObjectMapper;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.Map;
import java.util.UUID;

import static com.github.tomakehurst.wiremock.client.WireMock.*;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * What a payment becomes once the ledger has answered, and how a stuck payment is picked up again.
 */
@SpringBootTest(properties = "spring.datasource.hikari.connection-init-sql=SET lock_timeout = '3s'") // blocked = fail, not hang
class LedgerResultIntegrationTest extends AbstractIntegrationTest {

    private static final String TOPIC = "transaction.response";
    private static final Duration TIMEOUT = Duration.ofSeconds(15);

    @Autowired
    private PaymentRepository paymentRepository;
    @Autowired
    private PaymentRecoveryScheduler recoveryScheduler;
    @Autowired
    private KafkaTemplate<String, String> kafkaTemplate;
    @Autowired
    private ObjectMapper objectMapper;
    @Autowired
    private JdbcTemplate jdbcTemplate;

    @RegisterExtension
    static WireMockExtension wireMock = WireMockExtension.newInstance()
            .options(wireMockConfig().port(8081))
            .build();

    @BeforeEach
    void resetState() {
        jdbcTemplate.execute("TRUNCATE TABLE outbox_events, payments CASCADE");
        stubRisk("APPROVED");
        wireMock.stubFor(get(urlPathMatching("/mock-bank/status/.*")).willReturn(bankApproved()));
        wireMock.stubFor(WireMock.post("/mock-bank/pay").willReturn(bankApproved()));
    }

    @ParameterizedTest
    @CsvSource({
            "TRANSFER, TRANSFER",
            "DEPOSIT, DEPOSIT",
            "WITHDRAWAL, WITHDRAWAL_SETTLE"
    })
    void postedResult_completesPayment(PaymentType paymentType, String ledgerType) throws Exception {
        UUID paymentId = savePayment(paymentType, PaymentStatus.AUTHORIZED);

        publishResult(paymentId, ledgerType, "POSTED", "SUCCESS");

        awaitStatus(paymentId, PaymentStatus.COMPLETED);
    }

    @Test
    void rejectedTransfer_failsPaymentWithTheLedgersReason() throws Exception {
        UUID paymentId = savePayment(PaymentType.TRANSFER, PaymentStatus.AUTHORIZED);

        publishResult(paymentId, "TRANSFER", "REJECTED_NSF", "NSF");

        awaitStatus(paymentId, PaymentStatus.FAILED);
        assertThat(reload(paymentId).getErrorMessage()).contains("NSF");
        assertOutboxCount(0);
    }

    @ParameterizedTest
    @CsvSource({
            "DEPOSIT, DEPOSIT",
            "WITHDRAWAL, WITHDRAWAL_SETTLE"
    })
    void rejectedAfterTheBankMovedMoney_goesToManualReview(PaymentType paymentType, String ledgerType) throws Exception {
        UUID paymentId = savePayment(paymentType, PaymentStatus.AUTHORIZED);

        publishResult(paymentId, ledgerType, "REJECTED_VALIDATION", "VALIDATION");

        awaitStatus(paymentId, PaymentStatus.MANUAL_REVIEW);
    }

    @Test
    void rejectedReserve_failsWithdrawalWithoutCallingTheBank() throws Exception {
        UUID paymentId = savePayment(PaymentType.WITHDRAWAL, PaymentStatus.PENDING);

        publishResult(paymentId, "WITHDRAWAL_RESERVE", "REJECTED_NSF", "NSF");

        awaitStatus(paymentId, PaymentStatus.FAILED);
        wireMock.verify(0, getRequestedFor(urlPathMatching("/mock-bank/.*")));
        wireMock.verify(0, postRequestedFor(urlPathMatching("/mock-bank/.*")));
        assertOutboxCount(0);
    }

    @Test
    void lateOrRepeatedResult_doesNotChangeAFinishedPayment() throws Exception {
        UUID finished = savePayment(PaymentType.TRANSFER, PaymentStatus.COMPLETED);
        UUID marker = savePayment(PaymentType.TRANSFER, PaymentStatus.AUTHORIZED);

        publishResult(finished, "TRANSFER", "REJECTED_NSF", "NSF");
        publishResult(marker, "TRANSFER", "POSTED", "SUCCESS");

        awaitStatus(marker, PaymentStatus.COMPLETED);
        assertThat(reload(finished).getStatus()).isEqualTo(PaymentStatus.COMPLETED);
    }

    @ParameterizedTest
    @CsvSource({"PENDING", "RECOVERING"})
    void recovery_finishesAStuckPayment(PaymentStatus stuckIn) {
        UUID paymentId = saveStuckPayment(stuckIn);

        recoveryScheduler.recoverStuckPayment();

        assertThat(reload(paymentId).getStatus()).isEqualTo(PaymentStatus.AUTHORIZED);
        assertOutboxCount(1);
    }

    @Test
    void recovery_holdsAPaymentThatRiskWantsReviewed() {
        stubRisk("MANUAL_REVIEW");
        UUID paymentId = saveStuckPayment(PaymentStatus.PENDING);

        recoveryScheduler.recoverStuckPayment();

        assertThat(reload(paymentId).getStatus()).isEqualTo(PaymentStatus.MANUAL_REVIEW);
        assertThat(jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM outbox_events WHERE payload->'payload'->>'status' = 'POSTED'", Integer.class)).isZero();
    }

    private UUID saveStuckPayment(PaymentStatus status) {
        UUID paymentId = savePayment(PaymentType.TRANSFER, status);
        jdbcTemplate.update("UPDATE payments SET updated_at = LOCALTIMESTAMP - INTERVAL '1 day' WHERE id = ?", paymentId);
        return paymentId;
    }

    private UUID savePayment(PaymentType type, PaymentStatus status) {
        UUID userId = UUID.randomUUID();
        return paymentRepository.saveAndFlush(Payment.builder()
                .userId(userId)
                .receiverId(type == PaymentType.TRANSFER ? UUID.randomUUID() : userId)
                .type(type)
                .idempotencyKey("ledger-result-" + UUID.randomUUID())
                .amount(new BigDecimal("100.0000"))
                .currency(CurrencyType.USD)
                .status(status)
                .build()).getId();
    }

    /** Field names and values as the ledger's {@code TransactionResultEvent} writes them. */
    private void publishResult(UUID paymentId, String type, String status, String reasonCode) throws Exception {
        String message = objectMapper.writeValueAsString(Map.of(
                "referenceId", paymentId.toString(),
                "type", type,
                "status", status,
                "reasonCode", reasonCode,
                "message", "from the ledger",
                "timestamp", "2026-05-06T12:00:00Z"
        ));
        // One key, so results are consumed in the order they were sent
        kafkaTemplate.send(TOPIC, "ledger-result-test", message).get();
    }

    private void awaitStatus(UUID paymentId, PaymentStatus expected) {
        Awaitility.await().atMost(TIMEOUT)
                .untilAsserted(() -> assertThat(reload(paymentId).getStatus()).isEqualTo(expected));
    }

    private Payment reload(UUID paymentId) {
        return paymentRepository.findById(paymentId).orElseThrow();
    }

    private void stubRisk(String status) {
        wireMock.stubFor(WireMock.post("/mock-risk-engine/evaluate").willReturn(okJson(
                "{\"status\": \"" + status + "\", \"reason\": \"test\"}")));
    }

    private static com.github.tomakehurst.wiremock.client.ResponseDefinitionBuilder bankApproved() {
        return okJson("""
                {"transactionId": "3f8c2e4a-9b6d-4d91-8c7a-2f5b1e0d6a3f", "status": "APPROVED", "reasonCode": "SUCCESS"}
                """);
    }
}
