package org.example.paymentservice.integration.grpc;

import com.github.tomakehurst.wiremock.client.WireMock;
import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import com.google.protobuf.ByteString;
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
import org.example.paymentservice.signature.SignatureVerifier;
import org.example.paymentservice.signature.SignedRequest;
import org.example.paymentservice.support.ExternalServices;
import org.example.paymentservice.support.SignedRequests;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.extension.RegisterExtension;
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
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.assertj.core.api.Assertions.*;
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
    private SignatureVerifier signatureVerifier;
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
        // So that the receiver is known, and payments need no approval unless a test is about that
        jdbcTemplate.update("""
                INSERT INTO payments (id, user_id, receiver_id, type, idempotency_key, request_fingerprint, amount,
                                      currency, status, created_at, version)
                VALUES (gen_random_uuid(), ?, ?::uuid, 'TRANSFER', 'earlier', 'none', 1, 'USD', 'COMPLETED',
                        now() - interval '2 days', 0)
                """, caller, RECEIVER);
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
        SubmitPaymentResponse response = stub(caller).submitPayment(transfer("key-1", "10.5", RECEIVER));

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
        stub(caller).submitPayment(cash("/v1/deposits", "deposit", "50"));
        stub(caller).submitPayment(cash("/v1/withdrawals", "withdrawal", "20"));

        assertOutboxPayloadStatusBySenderAndType(caller, PaymentType.DEPOSIT, "POSTED", 1);
        assertOutboxPayloadStatusBySenderAndType(caller, PaymentType.WITHDRAWAL, "PENDING", 1);
    }

    @Test
    void repeatedRequestReturnsTheSameId_evenIfTheCallerNowWaitsLonger() throws Exception {
        String first = stub(caller).submitPayment(transfer("key-1", "10.0", RECEIVER)).getPending().getTransactionId();
        String second = stub(caller).submitPayment(
                        transfer("key-1", "10.00", RECEIVER).toBuilder().setMaxWaitMs(500).build())
                .getPending().getTransactionId();

        assertThat(second).isEqualTo(first);
        assertThat(failureOf(() -> stub(caller).submitPayment(transfer("key-1", "11", RECEIVER))))
                .isEqualTo(Status.Code.FAILED_PRECONDITION);
    }

    @Test
    void waitingCallersGetTheLedgersResultAsSoonAsItIsThere() throws Exception {
        SubmitPaymentRequest request = transfer("key-1", "10", RECEIVER).toBuilder().setMaxWaitMs(5000).build();

        try (ExecutorService callers = Executors.newFixedThreadPool(2)) {
            long start = System.nanoTime();
            Future<SubmitPaymentResponse> first = callers.submit(() -> stub(caller).submitPayment(request));
            UUID paymentId = awaitAuthorizedPayment();
            Future<SubmitPaymentResponse> retry = callers.submit(() -> stub(caller).submitPayment(request));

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
        SubmitPaymentRequest request = transfer("key-1", "10", RECEIVER);
        stub(caller).submitPayment(request); // so that the calls below only wait

        long start = System.nanoTime();
        assertThat(stub(caller).submitPayment(request.toBuilder().setMaxWaitMs(700).build()).hasPending()).isTrue();
        assertThat(Duration.ofNanos(System.nanoTime() - start))
                .isBetween(Duration.ofMillis(700), Duration.ofMillis(3000));

        assertThat(stub(caller).withDeadlineAfter(1500, TimeUnit.MILLISECONDS)
                .submitPayment(request.toBuilder().setMaxWaitMs(5000).build()).hasPending()).isTrue();
    }

    @Test
    void riskRefusalIsFinal_andDoesNotSayWhy() throws Exception {
        stubRisk("REJECTED");

        TerminalResult result = stub(caller).submitPayment(transfer("key-1", "10", RECEIVER)).getTerminal();

        assertThat(result.getStatus()).isEqualTo(PaymentStatus.FAILED);
        assertThat(result.getFailureReason()).isEqualTo(FailureReason.REFUSED);
        assertThat(result.toString()).doesNotContainIgnoringCase("risk");
    }

    /** Anyone who can tell the two apart knows that they were noticed. */
    @Test
    void paymentUnderReviewLooksLikeAnyUnfinishedOne() throws Exception {
        stubRisk("MANUAL_REVIEW");
        SubmitPaymentRequest request = transfer("key-1", "10", RECEIVER).toBuilder().setMaxWaitMs(700).build();

        long start = System.nanoTime();
        SubmitPaymentResponse response = stub(caller).submitPayment(request);

        assertThat(response.hasPending()).isTrue();
        assertThat(Duration.ofNanos(System.nanoTime() - start)).isGreaterThanOrEqualTo(Duration.ofMillis(650));

        GetPaymentStatusResponse status = stub(caller).getPaymentStatus(lookUp(response.getPending().getTransactionId()));
        assertThat(status.getUpdatedAt()).isEqualTo(status.getCreatedAt());
        assertThat(status.toString()).doesNotContainIgnoringCase("risk");
        assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM outbox_events", Integer.class)).isZero();
    }

    @Test
    void someoneElsesPaymentLooksLikeAMissingOne_andTheAttemptIsLogged(CapturedOutput output) throws Exception {
        String id = stub(caller).submitPayment(transfer("key-1", "10", RECEIVER)).getPending().getTransactionId();
        UUID stranger = UUID.randomUUID();

        Status missing = statusOf(() -> stub(stranger).getPaymentStatus(lookUp(UUID.randomUUID().toString())));
        Status foreign = statusOf(() -> stub(stranger).getPaymentStatus(lookUp(id)));
        Status foreignToReceiver = statusOf(() -> stub(UUID.fromString(RECEIVER)).getPaymentStatus(lookUp(id)));

        assertThat(missing.getCode()).isEqualTo(Status.Code.NOT_FOUND);
        assertThat(foreign.toString()).isEqualTo(missing.toString());
        assertThat(foreignToReceiver.toString()).isEqualTo(missing.toString());
        assertThat(output).contains("SECURITY: user " + stranger + " asked for payment " + id);
    }

    @Test
    void unusableRequestsAreRefused() {
        assertRefused(transfer("key-1", "0", RECEIVER));
        assertRefused(transfer("key-1", "10", "bob"));
        assertRefused(transfer("key-1", "10", caller.toString()));
        assertRefused(transfer("", "10", RECEIVER));
        assertRefused(transfer("two\nlines", "10", RECEIVER));
        assertRefused(transfer("k".repeat(256), "10", RECEIVER));
        assertRefused(transfer("key-1", "10", RECEIVER).toBuilder().setMaxWaitMs(-1).build());
        assertRefused(cash("/v1/refunds", "key-1", "10"));
    }

    @Test
    void whatTheUserDidNotSignIsRefused_andLogged(CapturedOutput output) {
        SubmitPaymentRequest signed = transfer("key-1", "10", RECEIVER);
        SignedHttpRequest request = signed.getSignedRequest();

        assertRefused(signed.toBuilder().setSignedRequest(request.toBuilder().setBody(
                ByteString.copyFromUtf8(request.getBody().toStringUtf8().replace("\"10\"", "\"900\"")))).build());
        assertRefused(signed.toBuilder().setSignedRequest(request.toBuilder().setIdempotencyKey("key-2")).build());
        assertRefused(signed.toBuilder().setSignedRequest(request.toBuilder().clearSignature()).build());
        assertRefused(SubmitPaymentRequest.newBuilder().setMaxWaitMs(0).build());
        // Correctly signed, but by a key that isn't the token's
        assertRefused(toProto(SignedRequests.sign(SignedRequests.ecKey(), "/v1/transfers", "key-1",
                transferBody("10", RECEIVER), Instant.now())));

        assertThat(output).contains("SECURITY: refused a payment of user " + caller);
    }

    /** Checks the signature again from the database alone, as someone settling a dispute would. */
    @Test
    void savedEvidenceStillProvesTheSignature_andCannotBeChanged() throws Exception {
        String id = stub(caller).submitPayment(transfer("key-1", "10.5", RECEIVER)).getPending().getTransactionId();
        stub(caller).submitPayment(transfer("key-1", "10.50", RECEIVER)); // a repeat adds nothing

        assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM payment_signatures", Integer.class)).isEqualTo(1);
        SignedRequest saved = jdbcTemplate.queryForObject("""
                SELECT * FROM payment_signatures s JOIN payments p ON p.id = s.payment_id WHERE p.id = ?::uuid
                """, (row, _) -> new SignedRequest(row.getString("target_uri"), row.getString("idempotency_key"),
                row.getBytes("body"), row.getString("signature_input"), row.getString("signature"),
                row.getString("public_key")), id);

        assertThatCode(() -> signatureVerifier.verify(saved, SignedRequests.thumbprint(SignedRequests.KEY)))
                .doesNotThrowAnyException();
        assertThat(new String(saved.body(), StandardCharsets.UTF_8)).isEqualTo(transferBody("10.5", RECEIVER));

        assertThatThrownBy(() -> jdbcTemplate.update("UPDATE payment_signatures SET signature = 'x'"))
                .hasMessageContaining("must not be changed");
        assertThatThrownBy(() -> jdbcTemplate.update("DELETE FROM payment_signatures"))
                .hasMessageContaining("must not be changed");
    }

    @Test
    void paymentToANewReceiver_goesThroughOnlyWithAnApprovalOfExactlyThatPayment() throws Exception {
        String stranger = UUID.randomUUID().toString();
        SubmitPaymentRequest request = transfer("key-1", "10", stranger);

        assertThat(stub(caller).submitPayment(request).getApprovalRequired().getReason())
                .isEqualTo(ApprovalReason.NEW_RECEIVER);
        assertPaymentCount(0);

        String token = token(caller, "payment-service", List.of(Map.of("type", "transfer", "idempotencyKey", "key-1",
                "receiverId", stranger, "amount", "10.00", "currency", "USD")));
        for (SubmitPaymentRequest other : List.of(transfer("key-1", "11", stranger), transfer("key-2", "10", stranger),
                transfer("key-1", "10", UUID.randomUUID().toString()))) {
            assertThat(stub(token).submitPayment(other).hasApprovalRequired()).isTrue();
        }
        assertPaymentCount(0);

        String id = stub(token).submitPayment(request).getPending().getTransactionId();
        assertThat(stub(token).submitPayment(request).getPending().getTransactionId()).isEqualTo(id);
        assertPaymentCount(1);
        assertThat(jdbcTemplate.queryForObject("SELECT approved FROM payments WHERE id = ?::uuid", Boolean.class, id))
                .isTrue();
    }

    @Test
    void callsWithoutATokenForThisServiceAreRefused() throws Exception {
        SubmitPaymentRequest request = transfer("key-1", "10", RECEIVER);

        assertThat(failureOf(() -> PaymentServiceGrpc.newBlockingStub(channel).submitPayment(request)))
                .isEqualTo(Status.Code.UNAUTHENTICATED);
        String ledgerToken = token(caller, "ledger-service");
        assertThat(failureOf(() -> stub(ledgerToken).submitPayment(request))).isEqualTo(Status.Code.UNAUTHENTICATED);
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

    private void assertRefused(SubmitPaymentRequest request) {
        assertThat(failureOf(() -> stub(caller).submitPayment(request))).isEqualTo(Status.Code.INVALID_ARGUMENT);
        assertPaymentCount(0);
    }

    private void assertPaymentCount(int expected) {
        assertThat(jdbcTemplate.queryForObject("SELECT COUNT(*) FROM payments WHERE idempotency_key <> 'earlier'", Integer.class)).isEqualTo(expected);
    }

    private static Status.Code failureOf(ThrowingCallable call) {
        return statusOf(call).getCode();
    }

    private static Status statusOf(ThrowingCallable call) {
        return catchThrowableOfType(StatusRuntimeException.class, call).getStatus();
    }

    private static SubmitPaymentRequest transfer(String key, String amount, String receiver) {
        return toProto(SignedRequests.sign(SignedRequests.KEY, "/v1/transfers", key, transferBody(amount, receiver),
                Instant.now()));
    }

    private static String transferBody(String amount, String receiver) {
        return "{\"receiverId\": \"" + receiver + "\", \"amount\": \"" + amount + "\", \"currency\": \"USD\"}";
    }

    private static SubmitPaymentRequest cash(String path, String key, String amount) {
        return toProto(SignedRequests.sign(SignedRequests.KEY, path, key,
                "{\"amount\": \"" + amount + "\", \"currency\": \"USD\"}", Instant.now()));
    }

    private static SubmitPaymentRequest toProto(SignedRequest request) {
        return SubmitPaymentRequest.newBuilder().setSignedRequest(SignedHttpRequest.newBuilder()
                .setTargetUri(request.targetUri()).setIdempotencyKey(request.idempotencyKey())
                .setBody(ByteString.copyFrom(request.body())).setSignatureInput(request.signatureInput())
                .setSignature(request.signature()).setPublicKey(request.publicKey())).build();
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
        return token(userId, audience, null);
    }

    private static String token(UUID userId, String audience, List<Map<String, Object>> approved) throws Exception {
        Instant now = Instant.now();
        SignedJWT jwt = new SignedJWT(
                new JWSHeader.Builder(JWSAlgorithm.PS256).type(new JOSEObjectType("at+jwt"))
                        .keyID(SIGNING_KEY.getKeyID()).build(),
                new JWTClaimsSet.Builder().issuer(ISSUER).audience(audience).subject(userId.toString())
                        .jwtID(UUID.randomUUID().toString()).issueTime(Date.from(now))
                        .claim("cnf", Map.of("jkt", SignedRequests.thumbprint(SignedRequests.KEY)))
                        .claim("authorization_details", approved)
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
