package org.example.paymentservice.core.exception;

import lombok.Getter;
import org.example.paymentservice.service.approval.ApprovalReason;

/**
 * Refused before anything was saved. The same request may be sent again once the user has approved it.
 */
@Getter
public class ApprovalRequiredException extends RuntimeException {

    private final ApprovalReason reason;

    public ApprovalRequiredException(ApprovalReason reason) {
        super("The user must approve this payment: " + reason);
        this.reason = reason;
    }
}
