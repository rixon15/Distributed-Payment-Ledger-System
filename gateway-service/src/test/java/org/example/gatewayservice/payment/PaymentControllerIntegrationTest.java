package org.example.gatewayservice.payment;

import com.google.protobuf.Timestamp;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import io.grpc.*;
import io.grpc.stub.StreamObserver;
import io.micrometer.core.instrument.MeterRegistry;
import org.example.gatewayservice.auth.InternalToken;
import org.example.gatewayservice.auth.PhantomTokenResolver;
import org.example.gatewayservice.support.OpenApiSpec;
import org.example.grpc.common.CurrencyType;
import org.example.grpc.common.Money;
import org.example.grpc.payment.*;
import org.example.grpc.payment.PaymentStatus;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.webmvc.test.autoconfigure.MockMvcBuilderCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.json.JsonCompareMode;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.ResultMatcher;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/** The whole gateway with its real JSON and gRPC setup; only token resolution and payment-service are faked. */
@SpringBootTest(properties = {
        "GATEWAY_REDIS_PASSWORD=test",
        "gateway.payments.result-wait=300ms",
        "gateway.payments.submit-deadline=1s"
})
@AutoConfigureMockMvc
class PaymentControllerIntegrationTest {

    private static final String ID = "7e610892-1f35-48f9-8bb9-0ee5d98e4e63";
    private static final String RECEIVER = "22222222-2222-2222-2222-222222222222";
    private static final String TRANSFER = """
            {"receiverId": "22222222-2222-2222-2222-222222222222", "amount": "10.50", "currency": "USD"}
            """;

    private static final FakePaymentService PAYMENTS = new FakePaymentService();
    private static final Server SERVER = startServer();

    @MockitoBean
    private PhantomTokenResolver phantomTokenResolver;
    @Autowired
    private MockMvc mockMvc;
    @Autowired
    private CircuitBreakerRegistry circuitBreakers;
    @Autowired
    private MeterRegistry meterRegistry;

    @DynamicPropertySource
    static void paymentServiceAddress(DynamicPropertyRegistry registry) {
        registry.add("spring.grpc.client.channels.payment-service.address", () -> "localhost:" + SERVER.getPort());
    }

    @BeforeEach
    void setUp() {
        circuitBreakers.getAllCircuitBreakers().forEach(CircuitBreaker::reset);
        PAYMENTS.received.clear();
        PAYMENTS.answer = observer -> complete(observer, pending());
        when(phantomTokenResolver.resolve(any())).thenReturn(new InternalToken("payment-service", "internal-jwt"));
    }

    @AfterAll
    static void stopServer() throws InterruptedException {
        SERVER.shutdownNow().awaitTermination(5, TimeUnit.SECONDS);
    }

    @Test
    void unfinishedTransfer_is202_withThePlaceToPoll() throws Exception {
        submit("/v1/transfers", TRANSFER)
                .andExpect(status().isAccepted())
                .andExpect(header().string("Location", "/v1/payments/" + ID))
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(content().json("{\"id\": \"" + ID + "\", \"status\": \"PENDING\"}",
                        JsonCompareMode.STRICT));

        assertThat(PAYMENTS.received).containsExactly(SubmitTransferRequest.newBuilder()
                .setReceiverId(RECEIVER).setIdempotencyKey("key-1").setAmount(usd("10.50")).setMaxWaitMs(300).build());
    }

    @Test
    void finishedPayment_is201_alsoWhenItFailed() throws Exception {
        PAYMENTS.answer = observer -> complete(observer, terminal(PaymentStatus.COMPLETED,
                FailureReason.FAILURE_REASON_UNSPECIFIED));
        submit("/v1/transfers", TRANSFER)
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.status").value("COMPLETED"))
                .andExpect(jsonPath("$.failureReason").doesNotExist());

        PAYMENTS.answer = observer -> complete(observer, terminal(PaymentStatus.FAILED,
                FailureReason.INSUFFICIENT_FUNDS));
        submit("/v1/transfers", TRANSFER)
                .andExpect(status().isCreated())
                .andExpect(header().string("Location", "/v1/payments/" + ID))
                .andExpect(jsonPath("$.status").value("FAILED"))
                .andExpect(jsonPath("$.failureReason").value("INSUFFICIENT_FUNDS"));
    }

    @Test
    void depositAndWithdrawal_reachTheirOwnMethods() throws Exception {
        String body = "{\"amount\": \"20\", \"currency\": \"USD\"}";

        submit("/v1/deposits", body).andExpect(status().isAccepted());
        submit("/v1/withdrawals", body).andExpect(status().isAccepted());

        assertThat(PAYMENTS.received).containsExactly(
                SubmitDepositRequest.newBuilder().setIdempotencyKey("key-1").setAmount(usd("20")).setMaxWaitMs(300).build(),
                SubmitWithdrawalRequest.newBuilder().setIdempotencyKey("key-1").setAmount(usd("20")).setMaxWaitMs(300).build());
    }

    @ParameterizedTest
    @CsvSource({"UNAVAILABLE, 503", "INTERNAL, 500", "UNKNOWN, 500", "CANCELLED, 499"})
    void failureThatMayHaveHappenedAfterSaving_saysTheOutcomeIsUnknown(Status.Code code, int httpStatus) throws Exception {
        PAYMENTS.answer = observer -> observer.onError(
                code.toStatus().withDescription("connection to payment_db lost").asRuntimeException());

        assertOutcomeUnknown(submit("/v1/transfers", TRANSFER), httpStatus)
                .andExpect(content().string(not(containsString("payment_db"))));
    }

    @Test
    void missedDeadline_is504_andSaysTheOutcomeIsUnknown() throws Exception {
        PAYMENTS.answer = _ -> { }; // never answers

        assertOutcomeUnknown(submit("/v1/transfers", TRANSFER), 504);
    }

    @Test
    void onlyAnUnavailableServiceSuggestsWhenToRetry() throws Exception {
        PAYMENTS.answer = observer -> observer.onError(Status.UNAVAILABLE.asRuntimeException());
        submit("/v1/transfers", TRANSFER).andExpect(header().string("Retry-After", "1"));

        PAYMENTS.answer = observer -> observer.onError(Status.INTERNAL.asRuntimeException());
        submit("/v1/transfers", TRANSFER).andExpect(header().doesNotExist("Retry-After"));
    }

    @Test
    void failingPaymentService_isNoLongerCalled_andKeysMustStillBeKept() throws Exception {
        PAYMENTS.answer = observer -> observer.onError(Status.UNAVAILABLE.asRuntimeException());
        for (int i = 0; i < 20; i++) submit("/v1/transfers", TRANSFER);
        PAYMENTS.received.clear();

        assertOutcomeUnknown(submit("/v1/transfers", TRANSFER), 503)
                .andExpect(header().string("Retry-After", "10"));
        lookUp(ID)
                .andExpect(status().isServiceUnavailable())
                .andExpect(header().string("Retry-After", "10"))
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON));

        assertThat(PAYMENTS.received).isEmpty();
        assertThat(circuitBreakers.circuitBreaker("ledger-service").getState()).isEqualTo(CircuitBreaker.State.CLOSED);
        assertThat(meterRegistry.get("resilience4j.circuitbreaker.state")
                .tags("name", "payment-service", "state", "open").gauge().value()).isEqualTo(1);
    }

    @Test
    void keyReusedForAnotherRequest_is422() throws Exception {
        PAYMENTS.answer = observer -> observer.onError(Status.FAILED_PRECONDITION.asRuntimeException());

        submit("/v1/transfers", TRANSFER)
                .andExpect(status().isUnprocessableContent())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.code").value("idempotency_key_reused"));
    }

    @Test
    void reachedLimit_is429_withTheReason() throws Exception {
        PAYMENTS.answer = observer -> observer.onError(Status.RESOURCE_EXHAUSTED
                .withDescription("Too many payments in a short time. Try again later.").asRuntimeException());

        submit("/v1/transfers", TRANSFER)
                .andExpect(status().isTooManyRequests())
                .andExpect(jsonPath("$.code").value("payment_limit_reached"))
                .andExpect(jsonPath("$.detail").value("Too many payments in a short time. Try again later."));
    }

    @Test
    void refusalByPaymentService_isDefinite() throws Exception {
        PAYMENTS.answer = observer -> observer.onError(Status.INVALID_ARGUMENT
                .withDescription("You cannot transfer money to your own account.").asRuntimeException());

        submit("/v1/transfers", TRANSFER)
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.detail").value("You cannot transfer money to your own account."))
                .andExpect(jsonPath("$.code").doesNotExist());
    }

    @Test
    void wrongFields_areAllNamedAtOnce() throws Exception {
        submit("/v1/transfers", "{\"receiverId\": \"bob\", \"amount\": \"0.00\"}")
                .andExpect(status().isBadRequest())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.errors[0].field").value("amount"))
                .andExpect(jsonPath("$.errors[1].field").value("currency"))
                .andExpect(jsonPath("$.errors[2].field").value("receiverId"))
                .andExpect(jsonPath("$.errors[2].message").value("must be a UUID"));

        assertThat(PAYMENTS.received).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "{\"amount\": 10.50, \"currency\": \"USD\"}",                           // number instead of string
            "{\"amount\": 10, \"currency\": \"USD\"}",
            "{\"amount\": \"10\", \"currency\": \"USD\", \"note\": \"hi\"}",        // unknown field
            "{\"amount\": \"10\", \"amount\": \"9999\", \"currency\": \"USD\"}",    // same field twice
            "{\"amount\": \"10\", \"currency\": \"USD\"} {}",                       // more than one document
            "{\"amount\": \"1e3\", \"currency\": \"USD\"}",
            "{\"amount\": \"-10\", \"currency\": \"USD\"}",
            "{\"amount\": \"10\", \"currency\": \"CURRENCY_TYPE_UNSPECIFIED\"}",
            "{\"amount\": \"10\", ",
            "null",
            ""
    })
    void ambiguousOrInvalidBody_isRefused(String body) throws Exception {
        submit("/v1/deposits", body)
                .andExpect(status().isBadRequest())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON));

        assertThat(PAYMENTS.received).isEmpty();
    }

    @Test
    void missingIdempotencyKey_is400() throws Exception {
        mockMvc.perform(authenticated(MockMvcRequestBuilders.post("/v1/transfers"))
                        .contentType(MediaType.APPLICATION_JSON).content(TRANSFER))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.detail").value(containsString("Idempotency-Key")));

        assertThat(PAYMENTS.received).isEmpty();
    }

    @Test
    void paymentCanBeLookedUp() throws Exception {
        lookUp(ID)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(ID))
                .andExpect(jsonPath("$.status").value("COMPLETED"))
                .andExpect(jsonPath("$.amount").value("10.5000"))
                .andExpect(jsonPath("$.currency").value("USD"))
                .andExpect(jsonPath("$.receiverId").value(RECEIVER))
                .andExpect(jsonPath("$.createdAt").value("2020-09-13T12:26:40Z"))
                .andExpect(jsonPath("$.updatedAt").value("2023-11-14T22:13:20Z"));
    }

    @ParameterizedTest
    @EnumSource(value = PaymentStatus.class, names = {"PENDING", "AUTHORIZED", "MANUAL_REVIEW"})
    void internalSteps_allLookPending(PaymentStatus internal) throws Exception {
        PAYMENTS.status = internal;
        try {
            lookUp(ID).andExpect(jsonPath("$.status").value("PENDING"));
        } finally {
            PAYMENTS.status = PaymentStatus.COMPLETED;
        }
    }

    @Test
    void unknownPayment_is404_andAMalformedIdIs400() throws Exception {
        lookUp("00000000-0000-0000-0000-000000000000").andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").doesNotExist());
        lookUp("not-a-uuid").andExpect(status().isBadRequest())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON));
    }

    private static ResultActions assertOutcomeUnknown(ResultActions result, int httpStatus) throws Exception {
        return result
                .andExpect(status().is(httpStatus))
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.code").value("payment_outcome_unknown"))
                .andExpect(jsonPath("$.detail").value(containsString("same Idempotency-Key")));
    }

    private ResultActions submit(String path, String body) throws Exception {
        return mockMvc.perform(authenticated(MockMvcRequestBuilders.post(path))
                .header("Idempotency-Key", "key-1").contentType(MediaType.APPLICATION_JSON).content(body));
    }

    private ResultActions lookUp(String id) throws Exception {
        return mockMvc.perform(authenticated(MockMvcRequestBuilders.get("/v1/payments/" + id)));
    }

    private static MockHttpServletRequestBuilder authenticated(
            MockHttpServletRequestBuilder request) {
        return request.header("Authorization", "DPoP opaque-token").header("DPoP", "proof");
    }

    private static Money usd(String amount) {
        return Money.newBuilder().setCurrency(CurrencyType.USD).setAmount(amount).build();
    }

    private static SubmitPaymentResponse pending() {
        return SubmitPaymentResponse.newBuilder().setPending(PendingResult.newBuilder().setTransactionId(ID)).build();
    }

    private static SubmitPaymentResponse terminal(PaymentStatus status, FailureReason reason) {
        return SubmitPaymentResponse.newBuilder().setTerminal(TerminalResult.newBuilder()
                .setTransactionId(ID).setStatus(status).setFailureReason(reason)).build();
    }

    private static <T> void complete(StreamObserver<T> observer, T answer) {
        observer.onNext(answer);
        observer.onCompleted();
    }

    private static Server startServer() {
        try {
            return Grpc.newServerBuilderForPort(0, InsecureServerCredentials.create()).addService(PAYMENTS).build().start();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    @TestConfiguration
    static class EveryAnswerIsDocumented {

        @Bean
        MockMvcBuilderCustomizer statusIsDocumented() throws IOException {
            ResultMatcher documented = OpenApiSpec.statusIsDocumented();
            return builder -> builder.alwaysExpect(documented);
        }
    }

    private static class FakePaymentService extends PaymentServiceGrpc.PaymentServiceImplBase {

        private final List<Object> received = new CopyOnWriteArrayList<>();
        private volatile Consumer<StreamObserver<SubmitPaymentResponse>> answer;
        private volatile PaymentStatus status = PaymentStatus.COMPLETED;

        @Override
        public void submitTransfer(SubmitTransferRequest request, StreamObserver<SubmitPaymentResponse> observer) {
            received.add(request);
            answer.accept(observer);
        }

        @Override
        public void submitDeposit(SubmitDepositRequest request, StreamObserver<SubmitPaymentResponse> observer) {
            received.add(request);
            answer.accept(observer);
        }

        @Override
        public void submitWithdrawal(SubmitWithdrawalRequest request, StreamObserver<SubmitPaymentResponse> observer) {
            received.add(request);
            answer.accept(observer);
        }

        @Override
        public void getPaymentStatus(GetPaymentStatusRequest request, StreamObserver<GetPaymentStatusResponse> observer) {
            if (!request.getTransactionId().equals(ID)) {
                observer.onError(Status.NOT_FOUND.asRuntimeException());
                return;
            }
            complete(observer, GetPaymentStatusResponse.newBuilder().setTransactionId(ID).setStatus(status)
                    .setAmount(usd("10.5000")).setReceiverId(RECEIVER)
                    .setCreatedAt(Timestamp.newBuilder().setSeconds(1_600_000_000))
                    .setUpdatedAt(Timestamp.newBuilder().setSeconds(1_700_000_000)).build());
        }
    }
}
