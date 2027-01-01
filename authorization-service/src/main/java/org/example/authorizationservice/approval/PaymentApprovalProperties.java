package org.example.authorizationservice.approval;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;
import java.util.Objects;

/**
 * @param ttl      how long after the user's decision a payment can be made with it
 * @param audience the only service that gets to see approvals
 */
@ConfigurationProperties(prefix = "payment-approval")
public record PaymentApprovalProperties(Duration ttl, String audience) {

    public PaymentApprovalProperties {
        Objects.requireNonNull(ttl, "payment-approval.ttl must be set");
        Objects.requireNonNull(audience, "payment-approval.audience must be set");
    }
}
