package org.example.gatewayservice.payment;

import com.google.protobuf.Timestamp;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.example.gatewayservice.core.error.GrpcStatusHttpMapper;
import org.example.gatewayservice.core.openapi.CommonErrors;
import org.example.gatewayservice.core.openapi.Problem;
import org.example.gatewayservice.grpc.CircuitOpenException;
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

/**
 * Submits payments and reports on them. The payer is never part of a request: payment-service takes it from the
 * internal token, and the payment itself from what the client signed.
 *
 * <p>A submission answers 201 once the payment has ended, whether it completed or failed, and 202 while it goes on.
 * A refused payment is not an HTTP error, because the request itself was handled and the payment can be looked up.
 */
@Slf4j
@CommonErrors
@RestController
@RequestMapping("/v1")
@RequiredArgsConstructor
public class PaymentController {

    private static final String IDEMPOTENCY_KEY = "Idempotency-Key";
    private static final String IDEMPOTENCY_KEY_DESCRIPTION = "A new random value for each payment the user wants to "
            + "make, and the same one whenever that request is repeated. Visible ASCII characters only.";

    private final PaymentServiceGrpc.PaymentServiceBlockingStub paymentServiceStub;
    private final PaymentProperties properties;
    private final SignedRequestFactory signedRequestFactory;

    @Operation(summary = "Pay another user", description = SubmitsPayment.OUTCOME_UNKNOWN)
    @SubmitsPayment
    @PostMapping("/transfers")
    public ResponseEntity<SubmittedPaymentResponse> transfer(
            @Parameter(description = IDEMPOTENCY_KEY_DESCRIPTION, schema = @Schema(minLength = 1, maxLength = 255))
            @RequestHeader(IDEMPOTENCY_KEY) String idempotencyKey,
            @Valid @RequestBody TransferRequest request) {
        return submit(idempotencyKey);
    }

    @Operation(summary = "Move money from the caller's bank to their balance", description = SubmitsPayment.OUTCOME_UNKNOWN)
    @SubmitsPayment
    @PostMapping("/deposits")
    public ResponseEntity<SubmittedPaymentResponse> deposit(
            @Parameter(description = IDEMPOTENCY_KEY_DESCRIPTION, schema = @Schema(minLength = 1, maxLength = 255))
            @RequestHeader(IDEMPOTENCY_KEY) String idempotencyKey,
            @Valid @RequestBody CashRequest request) {
        return submit(idempotencyKey);
    }

    @Operation(summary = "Move money from the caller's balance to their bank", description = SubmitsPayment.OUTCOME_UNKNOWN)
    @SubmitsPayment
    @PostMapping("/withdrawals")
    public ResponseEntity<SubmittedPaymentResponse> withdraw(
            @Parameter(description = IDEMPOTENCY_KEY_DESCRIPTION, schema = @Schema(minLength = 1, maxLength = 255))
            @RequestHeader(IDEMPOTENCY_KEY) String idempotencyKey,
            @Valid @RequestBody CashRequest request) {
        return submit(idempotencyKey);
    }

    @Operation(summary = "Look up one of the caller's own payments")
    @ApiResponse(responseCode = "200", description = "The payment")
    @ApiResponse(responseCode = "404", description = "No such payment, or it belongs to someone else", content = @Content(
            mediaType = "application/problem+json", schema = @Schema(implementation = Problem.class)))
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
                instant(payment.getCreatedAt()),
                instant(payment.getUpdatedAt()));
    }

    private static Instant instant(Timestamp timestamp) {
        return Instant.ofEpochSecond(timestamp.getSeconds(), timestamp.getNanos());
    }

    /**
     * The parsed body was only needed to tell the client about wrong fields. payment-service reads the payment from
     * the signed bytes itself, so nothing decided here can change it.
     */
    private ResponseEntity<SubmittedPaymentResponse> submit(String idempotencyKey) {
        SubmitPaymentRequest request = SubmitPaymentRequest.newBuilder()
                .setSignedRequest(signedRequestFactory.create(idempotencyKey))
                .setMaxWaitMs(maxWaitMs())
                .build();
        SubmitPaymentResponse response;

        try {
            response = paymentServiceStub
                    .withDeadlineAfter(properties.submitDeadline().toMillis(), TimeUnit.MILLISECONDS)
                    .submitPayment(request);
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
            case APPROVAL_REQUIRED -> throw problem(HttpStatus.FORBIDDEN, "approval_required",
                    explain(response.getApprovalRequired().getReason()), null);
            case RESULT_NOT_SET -> throw new IllegalStateException("payment-service sent an empty result");
        };
    }

    private static String explain(ApprovalReason reason) {
        String why = switch (reason) {
            case NEW_RECEIVER -> "You haven't paid this receiver before, or only recently. ";
            case LARGE_TOTAL -> "This is a large amount, alone or together with your other recent payments. ";
            case APPROVAL_REASON_UNSPECIFIED, UNRECOGNIZED -> "";
        };
        return why + "Approve the payment, then send the same request again.";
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

    private int maxWaitMs() {
        return Math.toIntExact(properties.resultWait().toMillis());
    }
}
