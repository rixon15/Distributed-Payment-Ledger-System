package org.example.gatewayservice.payment;

import com.fasterxml.jackson.annotation.JsonInclude;
import org.jspecify.annotations.Nullable;

import java.time.Instant;

@JsonInclude(JsonInclude.Include.NON_NULL)
public record PaymentResponse(
        String id,
        PaymentStatus status,
        @Nullable String failureReason,
        String amount,
        String currency,
        String receiverId,
        Instant updatedAt
) {
}
