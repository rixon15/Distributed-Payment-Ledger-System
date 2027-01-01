package org.example.paymentservice.service.approval;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.Objects;

/**
 * @param maxUnapprovedAmount what a user can pay per currency within {@code window} without approving a payment
 * @param window              rolling: ends now
 */
@ConfigurationProperties(prefix = "app.approval")
public record ApprovalProperties(BigDecimal maxUnapprovedAmount, Duration window) {

    /** A missing value must stop startup, not silently turn approvals off. */
    public ApprovalProperties {
        Objects.requireNonNull(maxUnapprovedAmount, "app.approval.max-unapproved-amount must be set");
        Objects.requireNonNull(window, "app.approval.window must be set");
    }
}
