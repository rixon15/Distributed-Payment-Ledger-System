package org.example.paymentservice.integration.review;

import com.github.tomakehurst.wiremock.client.WireMock;
import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import io.micrometer.core.instrument.MeterRegistry;
import org.awaitility.Awaitility;
import org.example.paymentservice.integration.base.AbstractIntegrationTest;
import org.example.paymentservice.model.*;
import org.example.paymentservice.repository.PaymentRepository;
import org.example.paymentservice.review.ReviewTool;
import org.example.paymentservice.scheduler.PaymentRecoveryScheduler;
import org.example.paymentservice.scheduler.StuckPaymentMonitor;
import org.example.paymentservice.support.ExternalServices;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.kafka.core.KafkaTemplate;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.math.BigDecimal;
import java.time.Duration;
import java.util.Arrays;
import java.util.UUID;
import java.util.function.Consumer;

import static com.github.tomakehurst.wiremock.client.WireMock.*;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * From giving up on a payment to an operator's decision. Decisions are made through the real command line tool, which
 * runs in a context of its own next to the service, like in production.
 */
@SpringBootTest(properties = "app.recovery.batch-size=2")
class ManualReviewIntegrationTest extends AbstractIntegrationTest {

    @Autowired
    private PaymentRepository paymentRepository;
    @Autowired
    private PaymentRecoveryScheduler recoveryScheduler;
    @Autowired
    private StuckPaymentMonitor monitor;
    @Autowired
    private MeterRegistry meterRegistry;
    @Autowired
    private KafkaTemplate<String, String> kafkaTemplate;
    @Autowired
    private JdbcTemplate jdbcTemplate;
    @Autowired
    private Environment environment;

    private String output;

    @RegisterExtension
    static WireMockExtension wireMock = WireMockExtension.newInstance()
            .options(wireMockConfig().port(ExternalServices.PORT))
            .build();

    @BeforeEach
    void resetState() {
        jdbcTemplate.execute("TRUNCATE TABLE outbox_events, payments CASCADE");
        wireMock.stubFor(WireMock.any(urlPathMatching("/mock-bank/.*")).willReturn(serverError()));
        wireMock.stubFor(WireMock.post("/mock-risk-engine/evaluate").willReturn(okJson(
                "{\"status\": \"MANUAL_REVIEW\", \"reason\": \"looks odd\"}")));
    }

    // --- Giving up ---

    @ParameterizedTest
    @CsvSource({
            // hours unfinished, attempts so far, expected; the run itself is one more attempt
            "25, 7, MANUAL_REVIEW",
            "25, 6, RECOVERING", // this service was down for a day: not enough attempts yet
            "23, 50, RECOVERING"
    })
    void givesUpOnlyAfterEnoughTimeAndEnoughAttempts(int hours, int attempts, PaymentStatus expected) {
        UUID id = save(PaymentType.WITHDRAWAL, p -> {
            p.setBankStepStarted(true);
            p.setRecoveryAttempts(attempts);
        });
        age(id, hours);

        recoveryScheduler.recoverStuckPayment();

        Payment payment = reload(id);
        assertThat(payment.getStatus()).isEqualTo(expected);
        assertThat(payment.getRecoveryAttempts()).isEqualTo(attempts + 1);
        assertThat(payment.getReviewReason())
                .isEqualTo(expected == PaymentStatus.MANUAL_REVIEW ? ReviewReason.BANK_SILENT : null);
        assertOutboxCount(0); // the funds stay reserved
    }

    @Test
    void waitsLongerAfterEveryAttempt_andWorksThroughMoreThanOneBatch() {
        for (int i = 0; i < 5; i++) {
            age(save(PaymentType.DEPOSIT, p -> p.setBankStepStarted(true)), 1);
        }

        recoveryScheduler.recoverStuckPayment();
        recoveryScheduler.recoverStuckPayment(); // nothing is due again yet

        assertThat(paymentRepository.findAll()).hasSize(5).allSatisfy(payment -> {
            assertThat(payment.getRecoveryAttempts()).isEqualTo(1);
            assertThat(payment.getNextRecoveryAt()).isAfter(payment.getUpdatedAt().plusMinutes(4));
        });
    }

    @Test
    void monitorCountsStuckPayments_includingThoseTheLedgerNeverAnswered() {
        age(save(PaymentType.TRANSFER, p -> p.setStatus(PaymentStatus.AUTHORIZED)), 2);
        age(save(PaymentType.DEPOSIT, _ -> { }), 2);
        save(PaymentType.DEPOSIT, _ -> { });
        age(save(PaymentType.TRANSFER, p -> p.setStatus(PaymentStatus.COMPLETED)), 2);
        inReview(PaymentType.TRANSFER, ReviewReason.RISK, _ -> { });

        monitor.check();

        assertThat(meterRegistry.get("payments.stuck").gauge().value()).isEqualTo(2);
        assertThat(meterRegistry.get("payments.in_review").gauge().value()).isEqualTo(1);
    }

    // --- Deciding ---

    @Test
    void silentBank_confirmedPayout_settlesTheWithdrawal() {
        UUID id = inReview(PaymentType.WITHDRAWAL, ReviewReason.BANK_SILENT, p -> p.setReserveRequested(true));

        assertThat(tool("approve", id, "--by=anna", "--note=bank called back", "--bank-ref=B-77")).isZero();

        assertThat(reload(id).getStatus()).isEqualTo(PaymentStatus.AUTHORIZED);
        assertThat(reload(id).getExternalTransactionId()).isEqualTo("B-77");
        assertOutboxPayloadStatusBySenderAndType(reload(id).getUserId(), PaymentType.WITHDRAWAL, "POSTED", 1);
        assertThat(jdbcTemplate.queryForMap("SELECT * FROM payment_reviews WHERE payment_id = ?", id))
                .containsEntry("operator", "anna").containsEntry("action", "APPROVE")
                .containsEntry("reason", "BANK_SILENT").containsEntry("note", "bank called back")
                .containsEntry("bank_reference", "B-77")
                .containsEntry("status_before", "MANUAL_REVIEW").containsEntry("status_after", "AUTHORIZED");
    }

    @Test
    void silentBank_confirmedNoPayout_releasesTheFunds() {
        UUID id = inReview(PaymentType.WITHDRAWAL, ReviewReason.BANK_SILENT, p -> p.setReserveRequested(true));

        assertThat(tool("reject", id, "--by=anna", "--note=never arrived", "--bank-ref=B-78")).isZero();

        assertThat(reload(id).getStatus()).isEqualTo(PaymentStatus.FAILED);
        assertThat(reload(id).getFailureReason()).isEqualTo(FailureReason.DECLINED_BY_BANK);
        assertOutboxPayloadStatusBySenderAndType(reload(id).getUserId(), PaymentType.WITHDRAWAL, "FAILED", 1);
    }

    @ParameterizedTest
    @CsvSource({
            "BANK_SILENT, approve, --note=x",      // no proof from the bank
            "BANK_SILENT, reject, --note=x",
            "RISK, approve, --bank-ref=x",         // no note
            "RISK, retry, --note=x",
            "NO_PROGRESS, approve, --note=x",
            "LEDGER_REFUSED, approve, --note=x",
            "LEDGER_REFUSED, reject, --note=x"
    })
    void decisionsThatMakeNoSense_areRefused_andChangeNothing(ReviewReason reason, String command, String option) {
        UUID id = inReview(PaymentType.WITHDRAWAL, reason, p -> p.setReserveRequested(true));

        assertThat(tool(command, id, "--by=anna", option)).isEqualTo(1);

        assertThat(output).contains("Refused: ");
        assertThat(reload(id).getStatus()).isEqualTo(PaymentStatus.MANUAL_REVIEW);
        assertOutboxCount(0);
        assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM payment_reviews", Integer.class)).isZero();
    }

    @Test
    void approvedRisk_continuesWithoutAskingTheRiskEngineAgain() {
        UUID id = inReview(PaymentType.TRANSFER, ReviewReason.RISK, _ -> { });

        assertThat(tool("approve", id, "--by=anna", "--note=known customer")).isZero();
        recoveryScheduler.recoverStuckPayment();

        assertThat(reload(id).getStatus()).isEqualTo(PaymentStatus.AUTHORIZED);
        wireMock.verify(0, postRequestedFor(urlPathEqualTo("/mock-risk-engine/evaluate")));
        assertThat(tool("reject", id, "--by=ben", "--note=too late")).isEqualTo(1);
    }

    @ParameterizedTest
    @CsvSource({"true, 1", "false, 0"})
    void rejectedRisk_tellsTheLedgerOnlyIfItWasAskedToReserve(boolean reserveRequested, int events) {
        UUID id = inReview(PaymentType.WITHDRAWAL, ReviewReason.RISK, p -> p.setReserveRequested(reserveRequested));

        assertThat(tool("reject", id, "--by=anna", "--note=fraud")).isZero();

        assertThat(reload(id).getStatus()).isEqualTo(PaymentStatus.FAILED);
        assertThat(reload(id).getFailureReason()).isEqualTo(FailureReason.REFUSED);
        assertOutboxPayloadStatusBySenderAndType(reload(id).getUserId(), PaymentType.WITHDRAWAL, "FAILED", events);
        assertOutboxCount(events);
    }

    @Test
    void retry_startsCountingFromZero() {
        UUID id = inReview(PaymentType.DEPOSIT, ReviewReason.BANK_SILENT, p -> {
            p.setBankStepStarted(true);
            p.setRecoveryAttempts(11);
        });
        age(id, 48);

        assertThat(tool("retry", id, "--by=anna", "--note=bank is back")).isZero();
        recoveryScheduler.recoverStuckPayment();

        assertThat(reload(id).getStatus()).isEqualTo(PaymentStatus.RECOVERING);
        assertThat(reload(id).getRecoveryAttempts()).isEqualTo(1);
    }

    @Test
    void listAndShow_describeWhatIsWaiting() {
        UUID flagged = inReview(PaymentType.TRANSFER, ReviewReason.RISK, _ -> { });
        UUID unanswered = save(PaymentType.TRANSFER, p -> p.setStatus(PaymentStatus.AUTHORIZED));
        age(unanswered, 2);

        assertThat(tool("list")).isZero();
        assertThat(output).contains("1 waiting for a decision", flagged + "  TRANSFER  100.0000 USD  MANUAL_REVIEW/RISK",
                "1 without an answer from the ledger", unanswered.toString());

        assertThat(tool("show", flagged)).isZero();
        assertThat(output).contains(flagged.toString(), "details: test");
        assertThat(tool("show", UUID.randomUUID())).isEqualTo(1);
        assertThat(tool("show")).isEqualTo(2);
    }

    // --- Ledger results that arrive during a review ---

    @Test
    void reserveDuringRiskReview_isRemembered_soThatApprovingGoesToTheBank() {
        UUID id = inReview(PaymentType.WITHDRAWAL, ReviewReason.RISK, p -> p.setReserveRequested(true));

        publishReserve(id, "POSTED", "SUCCESS");

        await(() -> assertThat(reload(id).isBankStepStarted()).isTrue());
        assertThat(reload(id).getStatus()).isEqualTo(PaymentStatus.MANUAL_REVIEW);
        wireMock.verify(0, anyRequestedFor(urlPathMatching("/mock-bank/.*")));

        assertThat(tool("approve", id, "--by=anna", "--note=fine")).isZero();
        wireMock.stubFor(get(urlPathMatching("/mock-bank/status/.*")).willReturn(okJson(
                "{\"transactionId\": \"3f8c2e4a-9b6d-4d91-8c7a-2f5b1e0d6a3f\", \"status\": \"APPROVED\", \"reasonCode\": \"OK\"}")));
        recoveryScheduler.recoverStuckPayment();
        assertThat(reload(id).getStatus()).isEqualTo(PaymentStatus.AUTHORIZED);
    }

    @Test
    void refusedReserveDuringReview_endsThePayment() {
        UUID id = inReview(PaymentType.WITHDRAWAL, ReviewReason.RISK, p -> p.setReserveRequested(true));

        publishReserve(id, "REJECTED_NSF", "NSF");

        await(() -> assertThat(reload(id).getStatus()).isEqualTo(PaymentStatus.FAILED));
        assertThat(reload(id).getFailureReason()).isEqualTo(FailureReason.INSUFFICIENT_FUNDS);
    }

    @Test
    void lateReserve_letsAPaymentWithoutProgressContinue() {
        UUID id = inReview(PaymentType.WITHDRAWAL, ReviewReason.NO_PROGRESS, p -> p.setReserveRequested(true));

        publishReserve(id, "POSTED", "SUCCESS");

        await(() -> wireMock.verify(1, getRequestedFor(urlPathEqualTo("/mock-bank/status/" + id))));
        assertThat(reload(id).getStatus()).isEqualTo(PaymentStatus.PENDING);
    }

    @ParameterizedTest
    @CsvSource({"BANK_SILENT", "LEDGER_REFUSED"})
    void repeatedReserve_neverSendsAReviewedPaymentToTheBankAgain(ReviewReason reason) {
        UUID id = inReview(PaymentType.WITHDRAWAL, reason, p -> p.setBankStepStarted(true));
        UUID marker = inReview(PaymentType.WITHDRAWAL, ReviewReason.RISK, _ -> { });

        publishReserve(id, "POSTED", "SUCCESS");
        publishReserve(marker, "POSTED", "SUCCESS");

        await(() -> assertThat(reload(marker).isBankStepStarted()).isTrue());
        assertThat(reload(id).getReviewReason()).isEqualTo(reason);
        wireMock.verify(0, anyRequestedFor(urlPathMatching("/mock-bank/.*")));
    }

    private int tool(String command, Object... arguments) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        String[] args = new String[arguments.length + 1];
        args[0] = command;
        for (int i = 0; i < arguments.length; i++) args[i + 1] = arguments[i].toString();

        String[] settings = Arrays.stream(new String[]{"url", "username", "password"})
                .map(name -> "--spring.datasource." + name + "=" + environment.getProperty("spring.datasource." + name))
                .toArray(String[]::new);

        int exitCode = ReviewTool.run(args, new PrintStream(out), settings);
        output = out.toString();
        return exitCode;
    }

    private UUID inReview(PaymentType type, ReviewReason reason, Consumer<Payment> changes) {
        return save(type, payment -> {
            payment.sendToReview(reason, "test");
            changes.accept(payment);
        });
    }

    private UUID save(PaymentType type, Consumer<Payment> changes) {
        UUID userId = UUID.randomUUID();
        Payment payment = Payment.builder()
                .userId(userId)
                .receiverId(type == PaymentType.TRANSFER ? UUID.randomUUID() : userId)
                .type(type)
                .idempotencyKey("review-" + UUID.randomUUID())
                .requestFingerprint("not-relevant-here")
                .amount(new BigDecimal("100.0000"))
                .currency(CurrencyType.USD)
                .status(PaymentStatus.PENDING)
                .build();
        changes.accept(payment);
        return paymentRepository.saveAndFlush(payment).getId();
    }

    private void age(UUID id, int hours) {
        jdbcTemplate.update("UPDATE payments SET created_at = created_at - make_interval(hours => ?) WHERE id = ?", hours, id);
    }

    private void publishReserve(UUID id, String status, String reasonCode) {
        kafkaTemplate.send("transaction.response", "review-test", """
                {"referenceId": "%s", "type": "WITHDRAWAL_RESERVE", "status": "%s", "reasonCode": "%s"}
                """.formatted(id, status, reasonCode)).join();
    }

    private static void await(org.awaitility.core.ThrowingRunnable assertion) {
        Awaitility.await().atMost(Duration.ofSeconds(15)).untilAsserted(assertion);
    }

    private Payment reload(UUID id) {
        return paymentRepository.findById(id).orElseThrow();
    }
}
