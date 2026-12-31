package org.example.paymentservice.dto;

import org.example.paymentservice.model.PaymentType;

import java.math.BigDecimal;
import java.util.UUID;

/**
 * A payment the caller asks for, already validated by the gRPC layer.
 *
 * @param receiverId destination user, only for transfer-like operations
 * @param idempotencyKey client-provided deduplication key, unique per user
 * @param type payment business type
 * @param amount requested amount, at most 4 decimals
 * @param currency ISO currency code string
 */
public record PaymentRequest(
        UUID receiverId,
        String idempotencyKey,
        PaymentType type,
        BigDecimal amount,
        String currency
) {
}
