package org.example.paymentservice.integration.grpc;

import com.github.tomakehurst.wiremock.client.WireMock;
import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import com.nimbusds.jose.JOSEObjectType;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import com.sun.net.httpserver.HttpServer;
import io.grpc.ManagedChannel;
import io.grpc.ManagedChannelBuilder;
import io.grpc.Metadata;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.stub.MetadataUtils;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.awaitility.Awaitility;
import org.example.grpc.common.CurrencyType;
import org.example.grpc.common.Money;
import org.example.grpc.payment.*;
import org.example.paymentservice.integration.base.AbstractIntegrationTest;
import org.example.paymentservice.model.PaymentType;
import org.example.paymentservice.support.ExternalServices;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;
import org.springframework.grpc.server.lifecycle.GrpcServerLifecycle;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Date;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static org.assertj.core.data.Offset.offset;

/** Over a real port, with a real signed token, against a real database. */
@SpringBootTest
@ExtendWith(OutputCaptureExtension.class)
class PaymentGrpcIntegrationTest extends AbstractIntegrationTest {

    private static final RSAKey SIGNING_KEY = signingKey();
    private static final HttpServer JWKS_SERVER = jwksServer();
    private static final String ISSUER = "http://localhost:" + JWKS_SERVER.getAddress().getPort();
    private static final String RECEIVER = UUID.randomUUID().toString();

    @Autowired
    private GrpcServerLifecycle grpcServer;
    @Autowired
    private JdbcTemplate jdbcTemplate;
    @Autowired
    private KafkaTemplate<String, String> kafkaTemplate;
    @Autowired
    private RedisMessageListenerContainer subscription;

    @RegisterExtension
    static WireMockExtension wireMock = WireMockExtension.newInstance()
            .options(wireMockConfig().port(ExternalServices.PORT))
            .build();

    private final UUID caller = UUID.randomUUID();
    private ManagedChannel channel;

    @DynamicPropertySource
    static void authProperties(DynamicPropertyRegistry registry) {
        registry.add("grpc.auth.issuer", () -> ISSUER);
        registry.add("grpc.auth.jwks-uri", () -> ISSUER + "/oauth2/jwks");
    }

    @BeforeEach
    void setUp() {
        jdbcTemplate.execute("TRUNCATE TABLE outbox_events, payments CASCADE");
        channel = ManagedChannelBuilder.forAddress("localhost", grpcServer.getPort()).usePlaintext().build();
        Awaitility.await().until(subscription::isListening);
        stubRisk("APPROVED");
        wireMock.stubFor(WireMock.post("/mock-bank/pay").willReturn(okJson("""
                {"transactionId": "3f8c2e4a-9b6d-4d91-8c7a-2f5b1e0d6a3f", "status": "APPROVED", "reasonCode": "SUCCESS"}
                """)));
    }

    @AfterEach
    void tearDown() throws InterruptedException {
        channel.shutdownNow().awaitTermination(5, TimeUnit.SECONDS);
    }

    @AfterAll
    static void stopJwksServer() {
        JWKS_SERVER.stop(0);
    }

    @Test
    void transferIsPaidByTheTokensUser_andCanBeLookedUp() throws Exception {
        SubmitPaymentResponse response = stub(caller).submitTransfer(transfer("key-1", "10.5", RECEIVER));

        assertThat(response.hasPending()).isTrue();
        assertOutboxCountBySenderAndType(caller, PaymentType.TRANSFER, 1);

        GetPaymentStatusResponse status = stub(caller).getPaymentStatus(lookUp(response.getPending().getTransactionId()));
        assertThat(status.getStatus()).isEqualTo(PaymentStatus.AUTHORIZED);
        assertThat(status.getAmount()).isEqualTo(usd("10.5000"));
        assertThat(status.getReceiverId()).isEqualTo(RECEIVER);
        assertThat(status.getUpdatedAt().getSeconds()).isCloseTo(Instant.now().getEpochSecond(),
                offset(60L));
    }

    @Test
    void depositAndWithdrawalAreAcceptedForTheTokensUser() throws Exception {
        stub(caller).submitDeposit(SubmitDepositRequest.newBuilder()
                .setIdempotencyKey("deposit").setAmount(usd("50")).build());
        stub(caller).submitWithdrawal(SubmitWithdrawalRequest.newBuilder()
                .setIdempotencyKey("withdrawal").setAmount(usd("20")).build());

        assertOutboxPayloadStatusBySenderAndType(caller, PaymentType.DEPOSIT, "POSTED", 1);
        assertOutboxPayloadStatusBySenderAndType(caller, PaymentType.WITHDRAWAL, "PENDING", 1);
    }

    @Test
    void repeatedRequestReturnsTheSameId_evenIfTheCallerNowWaitsLonger() throws Exception {
        SubmitTransferRequest request = transfer("key-1", "10.0", RECEIVER);

        String first = stub(caller).submitTransfer(request).getPending().getTransactionId();
        String second = stub(caller).submitTransfer(request.toBuilder().setAmount(usd("10.00")).setMaxWaitMs(500).build())
                .getPending().getTransactionId();

        assertThat(second).isEqualTo(first);
        assertThat(failureOf(() -> stub(caller).submitTransfer(transfer("key-1", "11", RECEIVER))))
                .isEqualTo(Status.Code.FAILED_PRECONDITION);
    }

    @Test
    void waitingCallersGetTheLedgersResultAsSoonAsItIsThere() throws Exception {
        SubmitTransferRequest request = transfer("key-1", "10", RECEIVER).toBuilder().setMaxWaitMs(5000).build();

        try (ExecutorService callers = Executors.newFixedThreadPool(2)) {
            long start = System.nanoTime();
            Future<SubmitPaymentResponse> first = callers.submit(() -> stub(caller).submitTransfer(request));
            UUID paymentId = awaitAuthorizedPayment();
            Future<SubmitPaymentResponse> retry = callers.submit(() -> stub(caller).submitTransfer(request));

            publishTransferResult(paymentId, "REJECTED_NSF", "NSF");

            TerminalResult expected = TerminalResult.newBuilder().setTransactionId(paymentId.toString())
                    .setStatus(PaymentStatus.FAILED).setFailureReason(FailureReason.INSUFFICIENT_FUNDS).build();
            assertThat(first.get().getTerminal()).isEqualTo(expected);
            assertThat(retry.get().getTerminal()).isEqualTo(expected);
            // Woken up, not found when the 5 seconds were over
            assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(4));
        }
    }

    @Test
    void waitEndsWithPending_afterMaxWaitOrJustBeforeTheDeadline() throws Exception {
        SubmitTransferRequest request = transfer("key-1", "10", RECEIVER);
        stub(caller).submitTransfer(request); // so that the calls below only wait

        long start = System.nanoTime();
        assertThat(stub(caller).submitTransfer(request.toBuilder().setMaxWaitMs(700).build()).hasPending()).isTrue();
        assertThat(Duration.ofNanos(System.nanoTime() - start))
                .isBetween(Duration.ofMillis(700), Duration.ofMillis(3000));

        assertThat(stub(caller).withDeadlineAfter(1500, TimeUnit.MILLISECONDS)
                .submitTransfer(request.toBuilder().setMaxWaitMs(5000).build()).hasPending()).isTrue();
    }

    @Test
    void riskRefusalIsFinal_andDoesNotSayWhy() throws Exception {
        stubRisk("REJECTED");

        TerminalResult result = stub(caller).submitTransfer(transfer("key-1", "10", RECEIVER)).getTerminal();

        assertThat(result.getStatus()).isEqualTo(PaymentStatus.FAILED);
        assertThat(result.getFailureReason()).isEqualTo(FailureReason.REFUSED);
        assertThat(result.toString()).doesNotContainIgnoringCase("risk");
    }

    /** Anyone who can tell the two apart knows that they were noticed. */
    @Test
    void paymentUnderReviewLooksLikeAnyUnfinishedOne() throws Exception {
        stubRisk("MANUAL_REVIEW");
        SubmitTransferRequest request = transfer("key-1", "10", RECEIVER).toBuilder().setMaxWaitMs(700).build();

        long start = System.nanoTime();
        SubmitPaymentResponse response = stub(caller).submitTransfer(request);

        assertThat(response.hasPending()).isTrue();
        assertThat(Duration.ofNanos(System.nanoTime() - start)).isGreaterThanOrEqualTo(Duration.ofMillis(650));

        GetPaymentStatusResponse status = stub(caller).getPaymentStatus(lookUp(response.getPending().getTransactionId()));
        assertThat(status.getUpdatedAt()).isEqualTo(status.getCreatedAt());
        assertThat(status.toString()).doesNotContainIgnoringCase("risk");
        assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM outbox_events", Integer.class)).isZero();
    }

    @Test
    void someoneElsesPaymentLooksLikeAMissingOne_andTheAttemptIsLogged(CapturedOutput output) throws Exception {
        String id = stub(caller).submitTransfer(transfer("key-1", "10", RECEIVER)).getPending().getTransactionId();
        UUID stranger = UUID.randomUUID();

        Status missing = statusOf(() -> stub(stranger).getPaymentStatus(lookUp(UUID.randomUUID().toString())));
        Status foreign = statusOf(() -> stub(stranger).getPaymentStatus(lookUp(id)));
        Status foreignToReceiver = statusOf(() -> stub(UUID.fromString(RECEIVER)).getPaymentStatus(lookUp(id)));

        assertThat(missing.getCode()).isEqualTo(Status.Code.NOT_FOUND);
        assertThat(foreign.toString()).isEqualTo(missing.toString());
        assertThat(foreignToReceiver.toString()).isEqualTo(missing.toString());
        assertThat(output).contains("SECURITY: user " + stranger + " asked for payment " + id);
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "0", "0.0000", "-10", "+10", "1e3", "10.00001", "10.", ".5", "1,000", "NaN", " 10",
            "1234567890123456"})
    void unusableAmountIsRefused(String amount) {
        assertRefused(transfer("key-1", amount, RECEIVER));
    }

    @Test
    void otherUnusableFieldsAreRefused() {
        assertRefused(transfer("", "10", RECEIVER));
        assertRefused(transfer("two\nlines", "10", RECEIVER));
        assertRefused(transfer("k".repeat(256), "10", RECEIVER));
        assertRefused(transfer("key-1", "10", RECEIVER).toBuilder().setMaxWaitMs(-1).build());
        assertRefused(transfer("key-1", "10", ""));
        assertRefused(transfer("key-1", "10", "1-1-1-1-1"));
        assertRefused(transfer("key-1", "10", caller.toString()));
        assertRefused(transfer("key-1", "10", RECEIVER).toBuilder()
                .setAmount(Money.newBuilder().setAmount("10")).build());
    }

    @Test
    void callsWithoutATokenForThisServiceAreRefused() throws Exception {
        SubmitTransferRequest request = transfer("key-1", "10", RECEIVER);

        assertThat(failureOf(() -> PaymentServiceGrpc.newBlockingStub(channel).submitTransfer(request)))
                .isEqualTo(Status.Code.UNAUTHENTICATED);
        String ledgerToken = token(caller, "ledger-service");
        assertThat(failureOf(() -> stub(ledgerToken).submitTransfer(request))).isEqualTo(Status.Code.UNAUTHENTICATED);
        assertPaymentCount(0);
    }

    private UUID awaitAuthorizedPayment() {
        return Awaitility.await().atMost(Duration.ofSeconds(3)).pollInterval(Duration.ofMillis(50)).until(
                () -> jdbcTemplate.queryForList("SELECT id FROM payments WHERE status = 'AUTHORIZED'", UUID.class),
                ids -> ids.size() == 1).getFirst();
    }

    private void publishTransferResult(UUID paymentId, String status, String reasonCode) throws Exception {
        kafkaTemplate.send("transaction.response", paymentId.toString(), """
                {"referenceId": "%s", "type": "TRANSFER", "status": "%s", "reasonCode": "%s"}
                """.formatted(paymentId, status, reasonCode)).get();
    }

    private void assertRefused(SubmitTransferRequest request) {
        assertThat(failureOf(() -> stub(caller).submitTransfer(request))).isEqualTo(Status.Code.INVALID_ARGUMENT);
        assertPaymentCount(0);
    }

    private void assertPaymentCount(int expected) {
        assertThat(jdbcTemplate.queryForObject("SELECT COUNT(*) FROM payments", Integer.class)).isEqualTo(expected);
    }

    private static Status.Code failureOf(ThrowingCallable call) {
        return statusOf(call).getCode();
    }

    private static Status statusOf(ThrowingCallable call) {
        return catchThrowableOfType(StatusRuntimeException.class, call).getStatus();
    }

    private static SubmitTransferRequest transfer(String key, String amount, String receiver) {
        return SubmitTransferRequest.newBuilder()
                .setIdempotencyKey(key).setAmount(usd(amount)).setReceiverId(receiver).build();
    }

    private static GetPaymentStatusRequest lookUp(String id) {
        return GetPaymentStatusRequest.newBuilder().setTransactionId(id).build();
    }

    private static Money usd(String amount) {
        return Money.newBuilder().setCurrency(CurrencyType.USD).setAmount(amount).build();
    }

    private static void stubRisk(String status) {
        wireMock.stubFor(WireMock.post("/mock-risk-engine/evaluate").willReturn(okJson(
                "{\"status\": \"" + status + "\", \"reason\": \"risk score 97\"}")));
    }

    private PaymentServiceGrpc.PaymentServiceBlockingStub stub(UUID userId) throws Exception {
        return stub(token(userId, "payment-service"));
    }

    private PaymentServiceGrpc.PaymentServiceBlockingStub stub(String token) {
        Metadata headers = new Metadata();
        headers.put(Metadata.Key.of("authorization", Metadata.ASCII_STRING_MARSHALLER), "Bearer " + token);
        return PaymentServiceGrpc.newBlockingStub(channel)
                .withInterceptors(MetadataUtils.newAttachHeadersInterceptor(headers));
    }

    private static String token(UUID userId, String audience) throws Exception {
        Instant now = Instant.now();
        SignedJWT jwt = new SignedJWT(
                new JWSHeader.Builder(JWSAlgorithm.PS256).type(new JOSEObjectType("at+jwt"))
                        .keyID(SIGNING_KEY.getKeyID()).build(),
                new JWTClaimsSet.Builder().issuer(ISSUER).audience(audience).subject(userId.toString())
                        .jwtID(UUID.randomUUID().toString()).issueTime(Date.from(now))
                        .expirationTime(Date.from(now.plusSeconds(60))).build());
        jwt.sign(new RSASSASigner(SIGNING_KEY));
        return jwt.serialize();
    }

    private static RSAKey signingKey() {
        try {
            return new RSAKeyGenerator(2048).keyID("test-key").generate();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static HttpServer jwksServer() {
        try {
            HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
            byte[] body = new JWKSet(SIGNING_KEY.toPublicJWK()).toString().getBytes(StandardCharsets.UTF_8);
            server.createContext("/oauth2/jwks", exchange -> {
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
                exchange.close();
            });
            server.start();
            return server;
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
