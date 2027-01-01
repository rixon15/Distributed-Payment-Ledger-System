package org.example.paymentservice.service.approval;

/** Why a payment needs the user's approval. A future behaviour analysis would add its own reason here. */
public enum ApprovalReason {
    NEW_RECEIVER,
    LARGE_TOTAL
}
