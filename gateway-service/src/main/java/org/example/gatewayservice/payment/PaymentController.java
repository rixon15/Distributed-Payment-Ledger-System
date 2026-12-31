package org.example.gatewayservice.payment;

import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.example.gatewayservice.core.error.GrpcStatusHttpMapper;
import org.example.gatewayservice.grpc.CircuitOpenException;
import org.example.grpc.common.CurrencyType;
import org.example.grpc.common.Money;
import org.example.grpc.payment.*;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.web.ErrorResponseException;
import org.springframework.web.bind.annotation.*;

import java.net.URI;
import java.time.Instant;
import java.util.OptionalLong;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;

/**
 * Submits payments and reports on them. The payer is never part of a request: payment-service takes it from the
 * internal token.
 *
 * <p>A submission answers 201 once the payment has ended, whether it completed or failed, and 202 while it goes on.
 * A refused payment is not an HTTP error, because the request itself was handled and the payment can be looked up.
 */
@Slf4j
@RestController
@RequestMapping("/v1")
@RequiredArgsConstructor
public class PaymentController {

    private static final String IDEMPOTENCY_KEY = "Idempotency-Key";

    private final PaymentServiceGrpc.PaymentServiceBlockingStub paymentServiceStub;
    private final PaymentProperties properties;

    @PostMapping("/transfers")
    public ResponseEntity<SubmittedPaymentResponse> transfer(@RequestHeader(IDEMPOTENCY_KEY) String idempotencyKey,
                                                             @Valid @RequestBody TransferRequest request) {
        return submit(stub -> stub.submitTransfer(SubmitTransferRequest.newBuilder()
                .setReceiverId(request.receiverId())
                .setIdempotencyKey(idempotencyKey)
                .setAmount(money(request.amount(), request.currency()))
                .setMaxWaitMs(maxWaitMs())
                .build()));
    }

    @PostMapping("/deposits")
    public ResponseEntity<SubmittedPaymentResponse> deposit(@RequestHeader(IDEMPOTENCY_KEY) String idempotencyKey,
                                                            @Valid @RequestBody CashRequest request) {
        return submit(stub -> stub.submitDeposit(SubmitDepositRequest.newBuilder()
                .setIdempotencyKey(idempotencyKey)
                .setAmount(money(request.amount(), request.currency()))
                .setMaxWaitMs(maxWaitMs())
                .build()));
    }

    @PostMapping("/withdrawals")
    public ResponseEntity<SubmittedPaymentResponse> withdraw(@RequestHeader(IDEMPOTENCY_KEY) String idempotencyKey,
                                                             @Valid @RequestBody CashRequest request) {
        return submit(stub -> stub.submitWithdrawal(SubmitWithdrawalRequest.newBuilder()
                .setIdempotencyKey(idempotencyKey)
                .setAmount(money(request.amount(), request.currency()))
                .setMaxWaitMs(maxWaitMs())
                .build()));
    }

    @GetMapping("/payments/{id}")
    public PaymentResponse getPayment(@PathVariable UUID id) {
        GetPaymentStatusResponse payment = paymentServiceStub.getPaymentStatus(
                GetPaymentStatusRequest.newBuilder().setTransactionId(id.toString()).build());

        return new PaymentResponse(
                payment.getTransactionId(),
                PaymentStatus.of(payment.getStatus()),
                failureReason(payment.getFailureReason()),
                payment.getAmount().getAmount(),
                payment.getAmount().getCurrency().name(),
                payment.getReceiverId(),
                Instant.ofEpochSecond(payment.getUpdatedAt().getSeconds(), payment.getUpdatedAt().getNanos()));
    }

    private ResponseEntity<SubmittedPaymentResponse> submit(
            Function<PaymentServiceGrpc.PaymentServiceBlockingStub, SubmitPaymentResponse> call) {
        SubmitPaymentResponse response;

        try {
            response = call.apply(paymentServiceStub.withDeadlineAfter(
                    properties.submitDeadline().toMillis(), TimeUnit.MILLISECONDS));
        } catch (StatusRuntimeException e) {
            throw translate(e);
        }

        return switch (response.getResultCase()) {
            case TERMINAL -> answer(HttpStatus.CREATED, new SubmittedPaymentResponse(
                    response.getTerminal().getTransactionId(),
                    PaymentStatus.of(response.getTerminal().getStatus()),
                    failureReason(response.getTerminal().getFailureReason())));
            case PENDING -> answer(HttpStatus.ACCEPTED, new SubmittedPaymentResponse(
                    response.getPending().getTransactionId(), PaymentStatus.PENDING, null));
            case RESULT_NOT_SET -> throw new IllegalStateException("payment-service sent an empty result");
        };
    }

    private static ResponseEntity<SubmittedPaymentResponse> answer(HttpStatus status, SubmittedPaymentResponse body) {
        return ResponseEntity.status(status).location(URI.create("/v1/payments/" + body.id())).body(body);
    }

    /**
     * Separates "refused, nothing happened" from "we can't tell". In the second case payment-service may have saved
     * the payment and still be working on it, so a client that starts over with a new key could pay twice.
     *
     * <p>A call refused by the open circuit breaker belongs to the second case too. This call was never sent, but it
     * may be the repeat of one that was.
     */
    private static RuntimeException translate(StatusRuntimeException e) {
        return switch (e.getStatus().getCode()) {
            case FAILED_PRECONDITION -> problem(HttpStatus.UNPROCESSABLE_CONTENT, "idempotency_key_reused",
                    "This Idempotency-Key was already used for a different request.", e);
            // payment-service words these for the user
            case RESOURCE_EXHAUSTED -> problem(HttpStatus.TOO_MANY_REQUESTS, "payment_limit_reached",
                    e.getStatus().getDescription(), e);
            // Refused before anything was saved: the usual translation is right
            case INVALID_ARGUMENT, UNAUTHENTICATED, PERMISSION_DENIED, UNIMPLEMENTED -> e;
            default -> outcomeUnknown(e);
        };
    }

    private static ErrorResponseException outcomeUnknown(StatusRuntimeException e) {
        OptionalLong retryAfter = CircuitOpenException.retryAfterSeconds(e.getStatus());

        if (retryAfter.isEmpty()) {
            log.warn("Outcome of a payment submission is unknown: {}", e.getStatus(), e);
        }

        ErrorResponseException problem = problem(GrpcStatusHttpMapper.toHttpStatus(e.getStatus().getCode()),
                "payment_outcome_unknown",
                "The payment may or may not have been accepted. Repeat the request with the same Idempotency-Key to "
                        + "find out. A new key could pay twice.", e);

        if (e.getStatus().getCode() == Status.Code.UNAVAILABLE) {
            problem.getHeaders().set(HttpHeaders.RETRY_AFTER, Long.toString(retryAfter.orElse(1)));
        }
        return problem;
    }

    private static ErrorResponseException problem(HttpStatusCode status, String code, String detail, Exception cause) {
        ProblemDetail problem = ProblemDetail.forStatusAndDetail(status, detail);
        problem.setProperty("code", code);
        return new ErrorResponseException(status, problem, cause);
    }

    private static String failureReason(FailureReason reason) {
        return reason == FailureReason.FAILURE_REASON_UNSPECIFIED ? null : reason.name();
    }

    private static Money money(String amount, String currency) {
        return Money.newBuilder().setAmount(amount).setCurrency(CurrencyType.valueOf(currency)).build();
    }

    private int maxWaitMs() {
        return Math.toIntExact(properties.resultWait().toMillis());
    }
}
