package org.example.paymentservice.grpc;

import io.grpc.Status;
import io.grpc.StatusException;
import io.grpc.StatusRuntimeException;
import lombok.extern.slf4j.Slf4j;
import org.example.grpcauth.exception.InsufficientScopeException;
import org.example.paymentservice.core.exception.IdempotencyKeyReusedException;
import org.example.paymentservice.core.exception.InvalidPaymentException;
import org.example.paymentservice.core.exception.PaymentNotFoundException;
import org.example.paymentservice.core.exception.VelocityLimitExceededException;
import org.example.paymentservice.signature.InvalidSignatureException;
import org.jspecify.annotations.Nullable;
import org.springframework.dao.NonTransientDataAccessResourceException;
import org.springframework.dao.TransientDataAccessException;
import org.springframework.grpc.server.exception.GrpcExceptionHandler;
import org.springframework.orm.jpa.JpaSystemException;
import org.springframework.stereotype.Component;
import org.springframework.transaction.CannotCreateTransactionException;

import java.sql.SQLException;

/**
 * Translates payment failures into gRPC statuses. Causes are logged here and never sent to the caller.
 *
 * <p>Returning {@code null} leaves the status to the auth-starter's handler and Spring gRPC's fallback.
 */
@Slf4j
@Component
public class PaymentGrpcExceptionHandler implements GrpcExceptionHandler {

    @Override
    public @Nullable StatusException handleException(Throwable exception) {
        return switch (exception) {
            case PaymentNotFoundException _ -> Status.NOT_FOUND.withDescription("Payment not found").asException();
            case IdempotencyKeyReusedException e ->
                    Status.FAILED_PRECONDITION.withDescription(e.getMessage()).asException();
            case InvalidPaymentException e -> Status.INVALID_ARGUMENT.withDescription(e.getMessage()).asException();
            case InvalidSignatureException e ->
                    Status.INVALID_ARGUMENT.withDescription(e.getMessage()).asException();
            case VelocityLimitExceededException e ->
                    Status.RESOURCE_EXHAUSTED.withDescription(e.getMessage()).asException();
            // Postgres unreachable or too slow
            case NonTransientDataAccessResourceException e -> unavailable(e);
            case TransientDataAccessException e -> unavailable(e);
            case CannotCreateTransactionException e -> unavailable(e);
            case JpaSystemException e when isPostgresShutdown(e) -> unavailable(e);
            // Deliberate refusals, which already carry a status or belong to the auth-starter's handler
            case StatusException _, StatusRuntimeException _, InsufficientScopeException _ -> null;
            default -> {
                // Spring gRPC's fallback answers UNKNOWN and logs only at DEBUG, so the cause would be lost
                log.error("Unexpected failure while serving a gRPC call", exception);
                yield null;
            }
        };
    }

    /** SQLSTATE 57P01 to 57P03: Postgres is stopping, crashed or not accepting connections yet. */
    private static boolean isPostgresShutdown(JpaSystemException exception) {
        return exception.getRootCause() instanceof SQLException e
                && e.getSQLState() != null
                && e.getSQLState().startsWith("57P0");
    }

    private static StatusException unavailable(Exception cause) {
        log.error("Storage unavailable while serving a gRPC call", cause);

        return Status.UNAVAILABLE.withDescription("Payments temporarily unavailable").asException();
    }
}
