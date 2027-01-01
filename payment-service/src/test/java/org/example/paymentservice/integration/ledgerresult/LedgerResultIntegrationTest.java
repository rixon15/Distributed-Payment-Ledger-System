package org.example.paymentservice.integration.ledgerresult;

import org.example.paymentservice.support.SignedRequests;
import com.github.tomakehurst.wiremock.client.ResponseDefinitionBuilder;
import com.github.tomakehurst.wiremock.client.WireMock;
import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import org.awaitility.Awaitility;
import org.example.paymentservice.dto.PaymentRequest;
import org.example.paymentservice.integration.base.AbstractIntegrationTest;
import org.example.paymentservice.model.CurrencyType;
import org.example.paymentservice.model.FailureReason;
import org.example.paymentservice.model.Payment;
import org.example.paymentservice.model.PaymentStatus;
import org.example.paymentservice.model.PaymentType;
import org.example.paymentservice.model.ReviewReason;
import org.example.paymentservice.repository.PaymentRepository;
import org.example.paymentservice.scheduler.PaymentRecoveryScheduler;
import org.example.paymentservice.service.PaymentService;
import org.example.paymentservice.support.ExternalServices;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.TransientDataAccessResourceException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import tools.jackson.databind.ObjectMapper;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

import static com.github.tomakehurst.wiremock.client.WireMock.*;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.doAnswer;

/**
 * What a payment becomes once the ledger has answered, and how a stuck payment is picked up again.
 */
@SpringBootTest(properties = {
        "spring.datasource.hikari.connection-init-sql=SET lock_timeout = '3s'", // blocked = fail, not hang
        "app.kafka.retry-max-interval-ms=200"
})
class LedgerResultIntegrationTest extends AbstractIntegrationTest {

    private static final String TOPIC = "transaction.response";
    private static final Duration TIMEOUT = Duration.ofSeconds(15);

    @MockitoSpyBean
    private PaymentRepository paymentRepository;
    @Autowired
    private PaymentService paymentService;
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
            .options(wireMockConfig().port(ExternalServices.PORT))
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
        assertThat(reload(paymentId).getFailureReason()).isEqualTo(FailureReason.INSUFFICIENT_FUNDS);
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
        assertThat(reload(paymentId).getReviewReason()).isEqualTo(ReviewReason.LEDGER_REFUSED);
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
    void bankStatusUnavailable_keepsTheFundsReservedUntilTheBankAnswers() throws Exception {
        wireMock.stubFor(get(urlPathMatching("/mock-bank/status/.*")).willReturn(serverError()));

        assertPaidByRecoveryOnceTheBankAnswers();
    }

    @Test
    void bankPaysButTheAnswerIsLost_doesNotReleaseTheFunds() throws Exception {
        wireMock.stubFor(get(urlPathMatching("/mock-bank/status/.*")).willReturn(okJson(
                "{\"status\": \"NOT_FOUND\", \"reasonCode\": \"UNKNOWN\"}")));
        wireMock.stubFor(WireMock.post("/mock-bank/pay").willReturn(bankApproved().withFixedDelay(3_500)));

        assertPaidByRecoveryOnceTheBankAnswers();
    }

    @Test
    void bankStillWorkingOnIt_isAskedAgainByRecovery() throws Exception {
        wireMock.stubFor(get(urlPathMatching("/mock-bank/status/.*")).willReturn(okJson(
                "{\"status\": \"PENDING\", \"reasonCode\": \"WAIT\"}")));

        assertPaidByRecoveryOnceTheBankAnswers();
    }

    static Stream<ResponseDefinitionBuilder> unclearAnswersToAPay() {
        return Stream.of(
                serverError(),
                bankApproved().withFixedDelay(3_500), // charged, but we stopped waiting
                okJson("{\"status\": \"PENDING\", \"reasonCode\": \"WAIT\"}")
        );
    }

    @ParameterizedTest
    @MethodSource("unclearAnswersToAPay")
    void depositWithoutAClearAnswer_isCreditedOnceTheBankConfirmsTheCharge(ResponseDefinitionBuilder answer) {
        wireMock.stubFor(WireMock.post("/mock-bank/pay").willReturn(answer));

        Payment deposit = submitDeposit();

        assertThat(deposit.getStatus()).isEqualTo(PaymentStatus.PENDING);
        assertOutboxCount(0);

        stubRisk("REJECTED"); // too late: the user may have been charged
        makeStale(deposit.getId());
        recoveryScheduler.recoverStuckPayment();

        assertThat(reload(deposit.getId()).getStatus()).isEqualTo(PaymentStatus.AUTHORIZED);
        assertOutboxPayloadStatusBySenderAndType(deposit.getUserId(), PaymentType.DEPOSIT, "POSTED", 1);
        assertOutboxCount(1);
        wireMock.verify(1, postRequestedFor(urlPathEqualTo("/mock-bank/pay")));
    }

    @Test
    void depositTheBankNeverSaw_isChargedByRecovery() {
        wireMock.stubFor(WireMock.post("/mock-bank/pay").willReturn(serverError()));
        Payment deposit = submitDeposit();

        wireMock.stubFor(get(urlPathMatching("/mock-bank/status/.*")).willReturn(okJson(
                "{\"status\": \"NOT_FOUND\", \"reasonCode\": \"UNKNOWN\"}")));
        wireMock.stubFor(WireMock.post("/mock-bank/pay").willReturn(bankApproved()));
        makeStale(deposit.getId());
        recoveryScheduler.recoverStuckPayment();

        assertThat(reload(deposit.getId()).getStatus()).isEqualTo(PaymentStatus.AUTHORIZED);
        // Both attempts name the same payment and the same card, so the bank can recognise the second one
        wireMock.verify(2, postRequestedFor(urlPathEqualTo("/mock-bank/pay"))
                .withRequestBody(containing(deposit.getId().toString()))
                .withRequestBody(containing("src_card_" + deposit.getUserId())));
    }

    @Test
    void declinedDeposit_failsWithTheBanksReason() {
        wireMock.stubFor(WireMock.post("/mock-bank/pay").willReturn(okJson(
                "{\"status\": \"DECLINED\", \"reasonCode\": \"CARD_EXPIRED\"}")));

        Payment deposit = submitDeposit();

        assertThat(deposit.getStatus()).isEqualTo(PaymentStatus.FAILED);
        assertThat(deposit.getErrorMessage()).contains("CARD_EXPIRED");
        assertOutboxCount(0);
    }

    @Test
    void resultThatKeepsFailing_isRetriedUntilItWorks() throws Exception {
        UUID paymentId = savePayment(PaymentType.TRANSFER, PaymentStatus.AUTHORIZED);
        Payment saved = reload(paymentId);
        AtomicInteger failures = new AtomicInteger();
        // More failures than the 10 attempts after which Spring Kafka skips a record by default
        doAnswer(_ -> {
            if (failures.incrementAndGet() <= 12) {
                throw new TransientDataAccessResourceException("database down");
            }
            return Optional.of(saved);
        }).when(paymentRepository).findById(paymentId);

        publishResult(paymentId, "TRANSFER", "POSTED", "SUCCESS");

        Awaitility.await().atMost(TIMEOUT).untilAsserted(() -> assertThat(statusInDb(paymentId)).isEqualTo("COMPLETED"));
    }

    @Test
    void unusableResults_doNotBlockTheOnesBehindThem() throws Exception {
        UUID paymentId = savePayment(PaymentType.TRANSFER, PaymentStatus.AUTHORIZED);

        kafkaTemplate.send(TOPIC, "ledger-result-test", "{ not json").get();
        publishResult(UUID.randomUUID(), "TRANSFER", "POSTED", "SUCCESS");
        publishResult(paymentId, "TRANSFER", "POSTED", "SUCCESS");

        awaitStatus(paymentId, PaymentStatus.COMPLETED);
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
        assertThat(reload(paymentId).getReviewReason()).isEqualTo(ReviewReason.RISK);
        assertOutboxCount(0);
    }

    /**
     * Reserves a withdrawal while the bank gives no clear answer, then lets the bank report it as paid. Risk refuses
     * everything meanwhile, which must not matter once the bank has been asked to pay.
     */
    private void assertPaidByRecoveryOnceTheBankAnswers() throws Exception {
        stubRisk("REJECTED");
        UUID paymentId = savePayment(PaymentType.WITHDRAWAL, PaymentStatus.PENDING);
        UUID marker = savePayment(PaymentType.TRANSFER, PaymentStatus.AUTHORIZED);

        publishResult(paymentId, "WITHDRAWAL_RESERVE", "POSTED", "SUCCESS");
        publishResult(marker, "TRANSFER", "POSTED", "SUCCESS");
        awaitStatus(marker, PaymentStatus.COMPLETED);

        assertThat(reload(paymentId).getStatus()).isEqualTo(PaymentStatus.PENDING);
        assertOutboxCount(0);

        wireMock.stubFor(get(urlPathMatching("/mock-bank/status/.*")).willReturn(bankApproved()));
        makeStale(paymentId);
        recoveryScheduler.recoverStuckPayment();

        Payment recovered = reload(paymentId);
        assertThat(recovered.getStatus()).isEqualTo(PaymentStatus.AUTHORIZED);
        assertOutboxPayloadStatusBySenderAndType(recovered.getUserId(), PaymentType.WITHDRAWAL, "POSTED", 1);
        assertOutboxCount(1);
    }

    private Payment submitDeposit() {
        String key = "deposit-" + UUID.randomUUID();
        return paymentService.processPayment(UUID.randomUUID(),
                new PaymentRequest(null, key, PaymentType.DEPOSIT, new BigDecimal("50.0000"), "USD"), SignedRequests.any(), true);
    }

    private UUID saveStuckPayment(PaymentStatus status) {
        UUID paymentId = savePayment(PaymentType.TRANSFER, status);
        makeStale(paymentId);
        return paymentId;
    }

    private void makeStale(UUID paymentId) {
        jdbcTemplate.update("UPDATE payments SET created_at = created_at - INTERVAL '10 minutes' WHERE id = ?", paymentId);
    }

    private String statusInDb(UUID paymentId) {
        return jdbcTemplate.queryForObject("SELECT status FROM payments WHERE id = ?", String.class, paymentId);
    }

    private UUID savePayment(PaymentType type, PaymentStatus status) {
        UUID userId = UUID.randomUUID();
        return paymentRepository.saveAndFlush(Payment.builder()
                .userId(userId)
                .receiverId(type == PaymentType.TRANSFER ? UUID.randomUUID() : userId)
                .type(type)
                .idempotencyKey("ledger-result-" + UUID.randomUUID())
                .requestFingerprint("not-relevant-here")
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

    private static ResponseDefinitionBuilder bankApproved() {
        return okJson("""
                {"transactionId": "3f8c2e4a-9b6d-4d91-8c7a-2f5b1e0d6a3f", "status": "APPROVED", "reasonCode": "SUCCESS"}
                """);
    }
}
