package org.example.paymentservice.grpc;

import com.google.protobuf.Timestamp;
import io.grpc.Context;
import io.grpc.Deadline;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.stub.StreamObserver;
import lombok.RequiredArgsConstructor;
import org.example.grpc.common.CurrencyType;
import org.example.grpc.common.Money;
import org.example.grpc.payment.*;
import org.example.grpcauth.GrpcAuthContext;
import org.example.paymentservice.dto.PaymentRequest;
import org.example.paymentservice.model.Payment;
import org.example.paymentservice.model.PaymentType;
import org.example.paymentservice.service.PaymentResultWaiter;
import org.example.paymentservice.service.PaymentService;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

/**
 * gRPC entry point for payments, and the only one.
 *
 * <p>Who pays always comes from the verified token, never from the request, so a caller cannot spend someone else's
 * money.
 */
@Service
@RequiredArgsConstructor
public class PaymentServiceGrpcImpl extends PaymentServiceGrpc.PaymentServiceImplBase {

    /** What fits DECIMAL(19, 4). Refuses exponents, signs and extra decimals instead of rounding money. */
    private static final Pattern AMOUNT = Pattern.compile("\\d{1,15}(\\.\\d{1,4})?");
    /** Visible ASCII, so a key can't forge log lines. */
    private static final Pattern IDEMPOTENCY_KEY = Pattern.compile("[\\x21-\\x7E]{1,255}");
    private static final Pattern UUID_FORMAT =
            Pattern.compile("[0-9a-fA-F]{8}(-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}");

    /** Kept back from the caller's deadline, so that "pending" still reaches it in time. */
    private static final Duration DEADLINE_MARGIN = Duration.ofMillis(200);

    private final PaymentService paymentService;
    private final PaymentResultWaiter resultWaiter;

    @Value("${app.payments.max-wait}")
    private Duration longestWait;

    @Override
    public void submitTransfer(SubmitTransferRequest request, StreamObserver<SubmitPaymentResponse> responseObserver) {
        submit(PaymentType.TRANSFER, uuid(request.getReceiverId(), "receiver_id"), request.getIdempotencyKey(),
                request.getAmount(), request.getMaxWaitMs(), responseObserver);
    }

    @Override
    public void submitDeposit(SubmitDepositRequest request, StreamObserver<SubmitPaymentResponse> responseObserver) {
        submit(PaymentType.DEPOSIT, null, request.getIdempotencyKey(), request.getAmount(), request.getMaxWaitMs(),
                responseObserver);
    }

    @Override
    public void submitWithdrawal(SubmitWithdrawalRequest request, StreamObserver<SubmitPaymentResponse> responseObserver) {
        submit(PaymentType.WITHDRAWAL, null, request.getIdempotencyKey(), request.getAmount(), request.getMaxWaitMs(),
                responseObserver);
    }

    @Override
    public void getPaymentStatus(GetPaymentStatusRequest request, StreamObserver<GetPaymentStatusResponse> responseObserver) {
        Payment payment = paymentService.getPayment(callerId(), uuid(request.getTransactionId(), "transaction_id"));

        // Until a payment has ended, changes are not shown: whether and when they stop would give away a manual review
        LocalDateTime updatedAt = payment.getStatus().isSettled() && payment.getUpdatedAt() != null
                ? payment.getUpdatedAt()
                : payment.getCreatedAt();

        responseObserver.onNext(GetPaymentStatusResponse.newBuilder()
                .setTransactionId(payment.getId().toString())
                .setStatus(statusOf(payment))
                .setAmount(Money.newBuilder()
                        .setCurrency(CurrencyType.valueOf(payment.getCurrency().name()))
                        .setAmount(payment.getAmount().toPlainString()))
                .setReceiverId(payment.getReceiverId().toString())
                .setFailureReason(failureReasonOf(payment))
                .setUpdatedAt(timestamp(updatedAt))
                .setCreatedAt(timestamp(payment.getCreatedAt()))
                .build());
        responseObserver.onCompleted();
    }

    private void submit(PaymentType type, UUID receiverId, String idempotencyKey, Money money, int maxWaitMs,
                        StreamObserver<SubmitPaymentResponse> responseObserver) {
        // Counted from here: the risk check and the bank use up part of the caller's patience
        long start = System.nanoTime();

        if (maxWaitMs < 0) {
            throw invalid("max_wait_ms must not be negative");
        }
        if (!IDEMPOTENCY_KEY.matcher(idempotencyKey).matches()) {
            throw invalid("idempotency_key must be 1 to 255 visible ASCII characters");
        }

        Payment payment = paymentService.processPayment(callerId(),
                new PaymentRequest(receiverId, idempotencyKey, type, amount(money), currency(money)));

        Duration wait = Duration.ofMillis(maxWaitMs).minusNanos(System.nanoTime() - start);
        payment = resultWaiter.await(payment, shortest(wait, longestWait, timeUntilDeadline()));

        responseObserver.onNext(toResponse(payment));
        responseObserver.onCompleted();
    }

    private Duration timeUntilDeadline() {
        Deadline deadline = Context.current().getDeadline();

        return deadline == null
                ? longestWait
                : Duration.ofNanos(deadline.timeRemaining(TimeUnit.NANOSECONDS)).minus(DEADLINE_MARGIN);
    }

    private static Duration shortest(Duration... durations) {
        return Collections.min(List.of(durations));
    }

    private static SubmitPaymentResponse toResponse(Payment payment) {
        SubmitPaymentResponse.Builder response = SubmitPaymentResponse.newBuilder();
        String id = payment.getId().toString();

        return switch (payment.getStatus()) {
            case COMPLETED, FAILED, REFUNDED -> response.setTerminal(TerminalResult.newBuilder()
                    .setTransactionId(id)
                    .setStatus(statusOf(payment))
                    .setFailureReason(failureReasonOf(payment))).build();
            case PENDING, RECOVERING, AUTHORIZED, MANUAL_REVIEW ->
                    response.setPending(PendingResult.newBuilder().setTransactionId(id)).build();
        };
    }

    private static PaymentStatus statusOf(Payment payment) {
        return switch (payment.getStatus()) {
            // RECOVERING is our own bookkeeping
            case PENDING, RECOVERING -> PaymentStatus.PENDING;
            case AUTHORIZED -> PaymentStatus.AUTHORIZED;
            case FAILED -> PaymentStatus.FAILED;
            case COMPLETED -> PaymentStatus.COMPLETED;
            case REFUNDED -> PaymentStatus.REFUNDED;
            case MANUAL_REVIEW -> PaymentStatus.MANUAL_REVIEW;
        };
    }

    private static FailureReason failureReasonOf(Payment payment) {
        return payment.getFailureReason() == null
                ? FailureReason.FAILURE_REASON_UNSPECIFIED
                : FailureReason.valueOf(payment.getFailureReason().name());
    }

    private static Timestamp timestamp(LocalDateTime time) {
        Instant instant = time.atZone(ZoneId.systemDefault()).toInstant();
        return Timestamp.newBuilder().setSeconds(instant.getEpochSecond()).setNanos(instant.getNano()).build();
    }

    private static UUID callerId() {
        return UUID.fromString(GrpcAuthContext.requirePrincipal().subject());
    }

    private static UUID uuid(String value, String field) {
        // UUID.fromString alone also accepts shortened forms such as "1-1-1-1-1"
        if (!UUID_FORMAT.matcher(value).matches()) {
            throw invalid(field + " must be a UUID");
        }
        return UUID.fromString(value);
    }

    private static BigDecimal amount(Money money) {
        if (!AMOUNT.matcher(money.getAmount()).matches() || new BigDecimal(money.getAmount()).signum() == 0) {
            throw invalid("amount must be a decimal above zero with at most 4 decimals");
        }
        return new BigDecimal(money.getAmount());
    }

    private static String currency(Money money) {
        return switch (money.getCurrency()) {
            case USD, EUR, RON -> money.getCurrency().name();
            case CURRENCY_TYPE_UNSPECIFIED, UNRECOGNIZED -> throw invalid("currency must be a supported currency");
        };
    }

    private static StatusRuntimeException invalid(String description) {
        return Status.INVALID_ARGUMENT.withDescription(description).asRuntimeException();
    }
}
