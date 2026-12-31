package org.example.gatewayservice.payment;

import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;

public record TransferRequest(
        @NotNull @Pattern(regexp = PaymentFormats.UUID, message = "must be a UUID") String receiverId,
        @NotNull @Pattern(regexp = PaymentFormats.AMOUNT, message = PaymentFormats.AMOUNT_MESSAGE) String amount,
        @NotNull @Pattern(regexp = PaymentFormats.CURRENCY, message = PaymentFormats.CURRENCY_MESSAGE) String currency
) {
}
