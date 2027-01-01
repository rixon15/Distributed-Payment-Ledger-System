package org.example.paymentservice.model;

import jakarta.persistence.*;
import lombok.*;

import java.time.Instant;
import java.util.UUID;

/**
 * The request a payment was created from, as the user signed it. Together with the payment's idempotency key this is
 * all that is needed to check the signature again later. A database trigger refuses changes to these rows.
 *
 * <p>It proves which key signed. That the key was this user's rests on the payment's user id, which came from the
 * verified token.
 */
@Entity
@Table(name = "payment_signatures")
@Getter
@Builder
@AllArgsConstructor
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class PaymentSignature {

    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    private UUID id;

    @Column(nullable = false, updatable = false)
    private UUID paymentId;

    @Column(nullable = false, updatable = false)
    private String targetUri;

    /** The exact bytes: the same JSON written differently would no longer match the signature. */
    @Column(nullable = false, updatable = false)
    private byte[] body;

    @Column(nullable = false, updatable = false)
    private String signatureInput;

    @Column(nullable = false, updatable = false)
    private String signature;

    /** As a JWK. */
    @Column(nullable = false, updatable = false)
    private String publicKey;

    @Column(nullable = false, updatable = false)
    private Instant createdAt;
}
