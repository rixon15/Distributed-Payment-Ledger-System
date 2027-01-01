package org.example.paymentservice.model;

import jakarta.persistence.*;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;
import org.example.paymentservice.dto.PaymentRequest;
import org.hibernate.annotations.CreationTimestamp;
import org.hibernate.annotations.UpdateTimestamp;
import org.springframework.data.domain.DomainEvents;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.Collection;
import java.util.List;
import java.util.UUID;


/**
 * Persistent payment lifecycle aggregate for API-driven payment requests.
 *
 * <p>Tracks idempotency, execution status, external bank correlation id, and
 * recovery-related state transitions.
 */
@Entity
@Table(name = "payments", indexes = {
        @Index(name = "idx_payments_user_id_created_at", columnList = "user_id, created_at"),
        @Index(name = "uc_payments_user_id_idempotency_key", columnList = "user_id, idempotency_key", unique = true)
})
@Data
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class Payment {

    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    private UUID id;

    /** Initiating user of the payment request. */
    @Column(nullable = false)
    private UUID userId;

    /** Destination user for transfer/payment/refund flows; null for some external flows. */
    private UUID receiverId;

    @Column(nullable = false)
    @Enumerated(EnumType.STRING)
    private PaymentType type;

    /** Client-provided deduplication key; unique per user, enforced in DB. */
    @Column(nullable = false)
    private String idempotencyKey;

    /** Hash of the request the key was first used for, see {@code RequestFingerprint}. */
    @Column(nullable = false, length = 64)
    private String requestFingerprint;

    @Column(nullable = false, precision = 19, scale = 4)
    private BigDecimal amount;

    @Column(nullable = false)
    @Enumerated(EnumType.STRING)
    private CurrencyType currency;

    /** The user approved exactly this payment with their password. Doesn't say whether it was necessary. */
    @Column(nullable = false, updatable = false)
    private boolean approved;

    @Column(nullable = false)
    @Enumerated(EnumType.STRING)
    private PaymentStatus status;

    /**
     * Set and committed before the bank is first asked to move money. From then on the bank may have done so, and only
     * its answer may end the payment.
     */
    @Column(nullable = false)
    private boolean bankStepStarted;

    /** External bank transaction correlation id, if available. */
    private String externalTransactionId;

    /** What the user may know about a failure. */
    @Enumerated(EnumType.STRING)
    private FailureReason failureReason;

    /** Internal detail, never sent out. */
    private String errorMessage;

    /** Set exactly while the status is {@code MANUAL_REVIEW}. */
    @Enumerated(EnumType.STRING)
    private ReviewReason reviewReason;

    /** An operator has overruled the risk engine, so it isn't asked again. */
    @Column(nullable = false)
    private boolean riskCleared;

    /** The ledger was asked to hold the funds of a withdrawal, so it must hear about it if the withdrawal fails. */
    @Column(nullable = false)
    private boolean reserveRequested;

    @Column(nullable = false)
    private int recoveryAttempts;

    /** Null until recovery first takes up the payment, see {@code RecoveryProperties}. */
    private LocalDateTime nextRecoveryAt;

    /** When an operator last let the payment go on by itself. */
    private LocalDateTime handedBackAt;

    @CreationTimestamp
    @Column(nullable = false)
    private LocalDateTime createdAt;

    @UpdateTimestamp
    private LocalDateTime updatedAt;

    /** Optimistic version used during concurrent updates. */
    @Version
    private Long version;

    /**
     * Called by Spring Data on every {@code save}, so no code path can settle a payment without announcing it.
     */
    @DomainEvents
    Collection<PaymentSettledEvent> domainEvents() {
        return status.isSettled() ? List.of(new PaymentSettledEvent(id)) : List.of();
    }

    /** Since when it is up to us, and not to an operator, to finish this payment. */
    public LocalDateTime unfinishedSince() {
        return handedBackAt != null ? handedBackAt : createdAt;
    }

    public void sendToReview(ReviewReason reason, String details) {
        status = PaymentStatus.MANUAL_REVIEW;
        reviewReason = reason;
        errorMessage = details;
    }

    /**
     * Reconstructs a request-like object from persisted payment state.
     *
     * <p>Used by recovery flow to resume business execution.
     */
    public PaymentRequest mapToRequest() {
        return new PaymentRequest(
                this.receiverId,
                this.idempotencyKey,
                this.type,
                this.amount,
                this.currency.toString()
        );
    }
}