package org.example.gatewayservice.payment;

import jakarta.validation.constraints.NotNull;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

import java.time.Duration;

/**
 * @param resultWait     how long a client is kept waiting for the final result before it gets a 202
 * @param submitDeadline how long payment-service may take to answer at all. Longer than {@code resultWait}, because
 *                       the risk engine and the bank are called before the wait for the ledger begins.
 */
@Validated
@ConfigurationProperties(prefix = "gateway.payments")
public record PaymentProperties(@NotNull Duration resultWait, @NotNull Duration submitDeadline) {

    public PaymentProperties {
        if (resultWait != null && submitDeadline != null && submitDeadline.compareTo(resultWait) <= 0) {
            throw new IllegalArgumentException("gateway.payments.submit-deadline must be longer than result-wait");
        }
    }
}
