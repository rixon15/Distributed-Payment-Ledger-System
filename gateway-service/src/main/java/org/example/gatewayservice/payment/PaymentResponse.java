package org.example.gatewayservice.payment;

import com.fasterxml.jackson.annotation.JsonInclude;
import org.jspecify.annotations.Nullable;

import java.time.Instant;

/**
 * @param createdAt lets an app say "this takes longer than usual". We don't: the reason may have to stay secret.
 * @param updatedAt when the payment ended, {@code createdAt} until then
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record PaymentResponse(
        String id,
        PaymentStatus status,
        @Nullable String failureReason,
        String amount,
        String currency,
        String receiverId,
        Instant createdAt,
        Instant updatedAt
) {
}
