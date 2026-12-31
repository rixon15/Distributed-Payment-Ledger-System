package com.openfashion.ledgerservice.grpc;

import com.openfashion.ledgerservice.core.exceptions.AccountNotFoundException;
import io.grpc.Status;
import io.grpc.StatusException;
import lombok.extern.slf4j.Slf4j;
import org.jspecify.annotations.Nullable;
import org.springframework.dao.NonTransientDataAccessResourceException;
import org.springframework.dao.TransientDataAccessException;
import org.springframework.data.redis.RedisSystemException;
import org.springframework.grpc.server.exception.GrpcExceptionHandler;
import org.springframework.orm.jpa.JpaSystemException;
import org.springframework.stereotype.Component;
import org.springframework.transaction.CannotCreateTransactionException;

import java.sql.SQLException;

/**
 * Translates ledger failures into gRPC statuses. Causes are logged here and never sent to the caller.
 *
 * <p>Anything not listed returns {@code null}, which leaves it to the auth-starter's handler and Spring gRPC's
 * fallback.
 */
@Slf4j
@Component
public class LedgerGrpcExceptionHandler implements GrpcExceptionHandler {

    @Override
    public @Nullable StatusException handleException(Throwable exception) {
        return switch (exception) {
            case AccountNotFoundException _ ->
                    Status.NOT_FOUND.withDescription("Account not found").asException();
            // Postgres or Redis unreachable or too slow
            case NonTransientDataAccessResourceException e -> unavailable(e);
            case TransientDataAccessException e -> unavailable(e);
            case RedisSystemException e -> unavailable(e);
            case CannotCreateTransactionException e -> unavailable(e);
            case JpaSystemException e when isPostgresShutdown(e) -> unavailable(e);
            default -> null;
        };
    }

    /**
     * SQLSTATE 57P01 to 57P03: Postgres is stopping, crashed or not accepting connections yet. Hibernate has no
     * category for them, so they arrive as the same generic exception as a genuine SQL bug, which must not be
     * reported as an outage.
     */
    private static boolean isPostgresShutdown(JpaSystemException exception) {
        return exception.getRootCause() instanceof SQLException e
                && e.getSQLState() != null
                && e.getSQLState().startsWith("57P0");
    }

    private static StatusException unavailable(Exception cause) {
        log.error("Storage unavailable while serving a gRPC call", cause);

        return Status.UNAVAILABLE.withDescription("Ledger temporarily unavailable").asException();
    }

}
