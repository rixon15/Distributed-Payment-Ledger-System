package org.example.paymentservice.service.velocity;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.Objects;

/**
 * All windows are rolling: they end now, instead of starting at a fixed time such as midnight.
 *
 * @param maxPayments          transfers and withdrawals per user within {@code paymentsWindow}
 * @param maxAmount            total per user and currency within {@code amountWindow}
 * @param newReceiverMaxAmount total per currency to a receiver who is still new to the user
 * @param newReceiverPeriod    how long ago a transfer to someone must have completed for them to stop being new
 */
@ConfigurationProperties(prefix = "app.velocity")
public record VelocityLimitProperties(
        int maxPayments,
        Duration paymentsWindow,
        BigDecimal maxAmount,
        Duration amountWindow,
        BigDecimal newReceiverMaxAmount,
        Duration newReceiverPeriod
) {

    /** A missing limit must stop startup, not silently allow everything or nothing. */
    public VelocityLimitProperties {
        if (maxPayments <= 0) {
            throw new IllegalArgumentException("app.velocity.max-payments must be set and above zero");
        }
        Objects.requireNonNull(paymentsWindow, "app.velocity.payments-window must be set");
        Objects.requireNonNull(maxAmount, "app.velocity.max-amount must be set");
        Objects.requireNonNull(amountWindow, "app.velocity.amount-window must be set");
        Objects.requireNonNull(newReceiverMaxAmount, "app.velocity.new-receiver-max-amount must be set");
        Objects.requireNonNull(newReceiverPeriod, "app.velocity.new-receiver-period must be set");
    }
}
