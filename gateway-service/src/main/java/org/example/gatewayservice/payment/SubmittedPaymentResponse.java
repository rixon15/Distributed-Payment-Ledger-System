package org.example.gatewayservice.payment;

import com.fasterxml.jackson.annotation.JsonInclude;
import org.jspecify.annotations.Nullable;

@JsonInclude(JsonInclude.Include.NON_NULL)
public record SubmittedPaymentResponse(String id, PaymentStatus status, @Nullable String failureReason) {
}
