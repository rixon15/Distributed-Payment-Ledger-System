package org.example.gatewayservice.payment;

import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;

/** A deposit or withdrawal: always between the caller's own bank account and their own balance. */
public record CashRequest(
        @NotNull @Pattern(regexp = PaymentFormats.AMOUNT, message = PaymentFormats.AMOUNT_MESSAGE) String amount,
        @NotNull @Pattern(regexp = PaymentFormats.CURRENCY, message = PaymentFormats.CURRENCY_MESSAGE) String currency
) {
}
