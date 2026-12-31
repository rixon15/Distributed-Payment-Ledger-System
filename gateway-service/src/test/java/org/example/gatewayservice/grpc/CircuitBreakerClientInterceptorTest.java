package org.example.gatewayservice.grpc;

import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreaker.State;
import io.grpc.*;
import io.grpc.inprocess.InProcessChannelBuilder;
import io.grpc.inprocess.InProcessServerBuilder;
import io.grpc.stub.StreamObserver;
import org.example.grpc.ledger.Balance;
import org.example.grpc.ledger.GetBalanceRequest;
import org.example.grpc.ledger.LedgerServiceGrpc;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.time.Duration;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/** Real calls to an in-process ledger, with a breaker that judges the last 4 calls and tries again with 2. */
class CircuitBreakerClientInterceptorTest {

    private static final int WINDOW = 4;

    private final AtomicInteger received = new AtomicInteger();
    /** What the ledger answers; null means it never does. */
    private volatile Status answer = Status.OK;

    private CircuitBreaker breaker;
    private Server server;
    private ManagedChannel channel;
    private LedgerServiceGrpc.LedgerServiceBlockingStub ledger;

    @BeforeEach
    void setUp() throws Exception {
        breaker = new CircuitBreakerConfiguration()
                .circuitBreakerRegistry(new CircuitBreakerProperties(WINDOW, 50, Duration.ofSeconds(10), 2))
                .circuitBreaker("ledger-service");

        String name = InProcessServerBuilder.generateName();
        server = InProcessServerBuilder.forName(name).directExecutor().addService(new FakeLedger()).build().start();
        channel = InProcessChannelBuilder.forName(name).directExecutor().build();
        ledger = LedgerServiceGrpc.newBlockingStub(channel)
                .withInterceptors(new CircuitBreakerClientInterceptor(breaker, Duration.ofSeconds(10)));
    }

    @AfterEach
    void tearDown() throws InterruptedException {
        channel.shutdownNow().awaitTermination(5, TimeUnit.SECONDS);
        server.shutdownNow().awaitTermination(5, TimeUnit.SECONDS);
    }

    @ParameterizedTest
    @EnumSource(value = Status.Code.class, names = {"UNAVAILABLE", "INTERNAL", "UNKNOWN"})
    void opensAfterHalfOfTheCallsFailed_andStopsCallingTheService(Status.Code failure) {
        call(Status.OK);
        call(Status.OK);
        call(failure.toStatus());
        assertThat(breaker.getState()).isEqualTo(State.CLOSED);
        call(failure.toStatus());
        assertThat(breaker.getState()).isEqualTo(State.OPEN);

        Status refused = call(Status.OK);

        assertThat(refused.getCode()).isEqualTo(Status.Code.UNAVAILABLE);
        assertThat(CircuitOpenException.retryAfterSeconds(refused)).hasValue(10);
        assertThat(received).hasValue(WINDOW);
    }

    @Test
    void missedDeadlinesCount() {
        for (int i = 0; i < WINDOW; i++) assertThat(call(null).getCode()).isEqualTo(Status.Code.DEADLINE_EXCEEDED);

        assertThat(breaker.getState()).isEqualTo(State.OPEN);
    }

    @ParameterizedTest
    @EnumSource(value = Status.Code.class, mode = EnumSource.Mode.EXCLUDE,
            names = {"OK", "UNAVAILABLE", "DEADLINE_EXCEEDED", "INTERNAL", "UNKNOWN"})
    void refusalsNeverOpenIt(Status.Code refusal) {
        for (int i = 0; i < 3 * WINDOW; i++) assertThat(call(refusal.toStatus()).getCode()).isEqualTo(refusal);

        assertThat(breaker.getState()).isEqualTo(State.CLOSED);
    }

    @Test
    void failureOfTheServiceItself_isNotMistakenForAnOpenBreaker() {
        assertThat(CircuitOpenException.retryAfterSeconds(call(Status.UNAVAILABLE))).isEmpty();
    }

    @Test
    void trialCallsDecideWhetherItClosesOrReopens() {
        breaker.transitionToOpenState();
        breaker.transitionToHalfOpenState();
        call(Status.UNAVAILABLE);
        call(Status.UNAVAILABLE);
        assertThat(breaker.getState()).isEqualTo(State.OPEN);

        breaker.transitionToHalfOpenState();
        call(Status.OK);
        call(Status.OK);
        assertThat(breaker.getState()).isEqualTo(State.CLOSED);
    }

    /** Would otherwise use up the trial calls and leave the breaker refusing everything for good. */
    @Test
    void abandonedTrialCallsAreGivenBack() {
        breaker.transitionToOpenState();
        breaker.transitionToHalfOpenState();
        for (int i = 0; i < 5; i++) assertThat(call(Status.CANCELLED).getCode()).isEqualTo(Status.Code.CANCELLED);

        call(Status.OK);
        call(Status.OK);
        assertThat(breaker.getState()).isEqualTo(State.CLOSED);
    }

    private Status call(Status answer) {
        this.answer = answer;
        try {
            ledger.withDeadlineAfter(answer == null ? 50 : 5_000, TimeUnit.MILLISECONDS)
                    .getBalance(GetBalanceRequest.getDefaultInstance());
            return Status.OK;
        } catch (StatusRuntimeException e) {
            return e.getStatus();
        }
    }

    private class FakeLedger extends LedgerServiceGrpc.LedgerServiceImplBase {

        @Override
        public void getBalance(GetBalanceRequest request, StreamObserver<Balance> observer) {
            received.incrementAndGet();
            if (answer == null) return;
            if (!answer.isOk()) {
                observer.onError(answer.asRuntimeException());
                return;
            }
            observer.onNext(Balance.getDefaultInstance());
            observer.onCompleted();
        }
    }
}
