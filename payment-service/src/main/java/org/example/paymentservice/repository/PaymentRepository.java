package org.example.paymentservice.repository;

import org.example.paymentservice.model.CurrencyType;
import org.example.paymentservice.model.Payment;
import org.example.paymentservice.model.PaymentStatus;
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

    /** The part of {@link #sumOutgoingSince} that the user was never asked about. */
    @Query("""
            SELECT coalesce(sum(p.amount), 0) FROM Payment p
            WHERE p.userId = :userId AND p.createdAt > :since AND p.type <> PaymentType.DEPOSIT
            AND p.currency = :currency AND p.status <> PaymentStatus.FAILED AND p.approved = false
            """)
    BigDecimal sumUnapprovedOutgoingSince(@Param("userId") UUID userId, @Param("currency") CurrencyType currency,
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
     * Locks unfinished payments that recovery should take up: new ones after the first delay, the others once their
     * next attempt is due. {@code RECOVERING} is included for attempts that failed or crashed.
     *
     * <p>{@code SKIP LOCKED} lets several instances share the work.
     */
    @Query(value = """
        SELECT * FROM payments
        WHERE status IN ('PENDING', 'RECOVERING')
        AND (next_recovery_at <= :now OR (next_recovery_at IS NULL AND created_at <= :createdBefore))
        ORDER BY coalesce(next_recovery_at, created_at)
        LIMIT :limit
        FOR UPDATE SKIP LOCKED
        """, nativeQuery = true)
    List<Payment> findDueForRecovery(@Param("now") LocalDateTime now,
                                     @Param("createdBefore") LocalDateTime createdBefore, @Param("limit") int limit);

    @Query("""
            SELECT count(p) FROM Payment p
            WHERE p.status IN (PaymentStatus.PENDING, PaymentStatus.RECOVERING, PaymentStatus.AUTHORIZED)
            AND coalesce(p.handedBackAt, p.createdAt) < :before
            """)
    long countUnfinishedSince(@Param("before") LocalDateTime before);

    @Query("SELECT count(p) FROM Payment p WHERE p.status = PaymentStatus.MANUAL_REVIEW")
    long countInReview();

    List<Payment> findByStatusOrderByCreatedAt(PaymentStatus status);

    List<Payment> findByStatusAndCreatedAtBeforeOrderByCreatedAt(PaymentStatus status, LocalDateTime before);
}
