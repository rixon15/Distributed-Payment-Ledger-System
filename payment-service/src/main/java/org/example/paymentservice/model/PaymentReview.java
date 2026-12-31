package org.example.paymentservice.model;

import jakarta.persistence.*;
import lombok.*;

import java.time.Instant;
import java.util.UUID;

/** One decision by an operator. Rows are only ever added. */
@Entity
@Table(name = "payment_reviews")
@Getter
@Builder
@AllArgsConstructor
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class PaymentReview {

    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    private UUID id;

    @Column(nullable = false, updatable = false)
    private UUID paymentId;

    /** As typed in by the operator, so a claim and not a proof. */
    @Column(nullable = false, updatable = false)
    private String operator;

    @Column(nullable = false, updatable = false)
    @Enumerated(EnumType.STRING)
    private ReviewAction action;

    /** Why the payment was under review when this was decided. */
    @Column(nullable = false, updatable = false)
    @Enumerated(EnumType.STRING)
    private ReviewReason reason;

    @Column(nullable = false, updatable = false)
    private String note;

    /** The bank's reference for what it told the operator. */
    @Column(updatable = false)
    private String bankReference;

    @Column(nullable = false, updatable = false)
    @Enumerated(EnumType.STRING)
    private PaymentStatus statusBefore;

    @Column(nullable = false, updatable = false)
    @Enumerated(EnumType.STRING)
    private PaymentStatus statusAfter;

    @Column(nullable = false, updatable = false)
    private Instant createdAt;
}
