package org.example.paymentservice.repository;

import org.example.paymentservice.model.CurrencyType;
import org.example.paymentservice.model.Payment;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Repository for persisted payment lifecycle records.
 *
 * <p>Supports idempotency checks and recovery selection for stale pending payments.
 */
@Repository
public interface PaymentRepository extends JpaRepository<Payment, UUID> {

    /**
     * Finds the payment a user created with an idempotency key. Keys of other users are never considered.
     *
     * @return existing payment if already created
     */
    Optional<Payment> findByUserIdAndIdempotencyKey(UUID userId, String idempotencyKey);

    /**
     * Waits for, then holds, a lock on one user until the transaction ends. An advisory lock, because this database
     * has no row per user that could be locked. The cast is only there because JPA can't read Postgres's void.
     */
    @Query(value = "SELECT CAST(pg_advisory_xact_lock(hashtextextended(:userId, 0)) AS text)", nativeQuery = true)
    String lockUser(@Param("userId") String userId);

    @Query("""
            SELECT count(p) FROM Payment p
            WHERE p.userId = :userId AND p.createdAt > :since AND p.type <> PaymentType.DEPOSIT
            """)
    long countOutgoingSince(@Param("userId") UUID userId, @Param("since") LocalDateTime since);

    /** Failed payments moved no money. Unfinished ones still may, so they count. */
    @Query("""
            SELECT coalesce(sum(p.amount), 0) FROM Payment p
            WHERE p.userId = :userId AND p.createdAt > :since AND p.type <> PaymentType.DEPOSIT
            AND p.currency = :currency AND p.status <> PaymentStatus.FAILED
            """)
    BigDecimal sumOutgoingSince(@Param("userId") UUID userId, @Param("currency") CurrencyType currency,
                                @Param("since") LocalDateTime since);

    @Query("""
            SELECT coalesce(sum(p.amount), 0) FROM Payment p
            WHERE p.userId = :userId AND p.receiverId = :receiverId AND p.type = PaymentType.TRANSFER
            AND p.currency = :currency AND p.status <> PaymentStatus.FAILED
            """)
    BigDecimal sumTransfersTo(@Param("userId") UUID userId, @Param("receiverId") UUID receiverId,
                              @Param("currency") CurrencyType currency);

    @Query("""
            SELECT count(p) > 0 FROM Payment p
            WHERE p.userId = :userId AND p.receiverId = :receiverId AND p.type = PaymentType.TRANSFER
            AND p.status = PaymentStatus.COMPLETED AND p.createdAt < :before
            """)
    boolean hasCompletedTransferBefore(@Param("userId") UUID userId, @Param("receiverId") UUID receiverId,
                                       @Param("before") LocalDateTime before);

    /**
     * Claims stale payments for recovery processing. {@code RECOVERING} is included for payments whose previous
     * recovery attempt failed or crashed.
     *
     * <p>Uses {@code FOR UPDATE SKIP LOCKED} semantics to reduce worker contention.
     *
     * @param threshold upper bound for stale {@code updated_at}
     * @param limit max number of rows to claim
     * @return recoverable payments
     */
    @Query(value = """
        SELECT * FROM payments
        WHERE status IN ('PENDING', 'RECOVERING')
        AND updated_at < :threshold
        ORDER BY updated_at
        LIMIT :limit
        FOR UPDATE SKIP LOCKED
        """, nativeQuery = true)
    List<Payment> findStuckPaymentsForRecovery(
            @Param("threshold") LocalDateTime threshold,
            @Param("limit") int limit
    );
}
