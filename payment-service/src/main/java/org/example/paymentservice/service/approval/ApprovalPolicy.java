package org.example.paymentservice.service.approval;

import lombok.RequiredArgsConstructor;
import org.example.paymentservice.core.exception.ApprovalRequiredException;
import org.example.paymentservice.dto.PaymentRequest;
import org.example.paymentservice.model.CurrencyType;
import org.example.paymentservice.model.PaymentType;
import org.example.paymentservice.repository.PaymentRepository;
import org.example.paymentservice.service.velocity.VelocityLimiter;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.UUID;

/**
 * Decides which transfers and withdrawals the user must approve on authorization-service's page, with their password.
 *
 * <p>Comes on top of the velocity limits, which an approval doesn't lift: someone who is being deceived approves too.
 */
@Component
@RequiredArgsConstructor
public class ApprovalPolicy {

    private final PaymentRepository paymentRepository;
    private final VelocityLimiter velocityLimiter;
    private final ApprovalProperties properties;

    /**
     * Must run under the user's {@linkplain VelocityLimiter#lock lock}, in the transaction that goes on to insert the
     * payment. Otherwise several payments at once could each look small enough.
     *
     * @throws ApprovalRequiredException if the payment can't be made without an approval
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void check(UUID userId, PaymentRequest request) {
        if (request.type() == PaymentType.TRANSFER && !velocityLimiter.isKnownReceiver(userId, request.receiverId())) {
            throw new ApprovalRequiredException(ApprovalReason.NEW_RECEIVER);
        }

        // The total and not the single amount, or a large payment could be split into small ones
        BigDecimal unapproved = paymentRepository.sumUnapprovedOutgoingSince(
                userId, CurrencyType.valueOf(request.currency()), LocalDateTime.now().minus(properties.window()));
        if (unapproved.add(request.amount()).compareTo(properties.maxUnapprovedAmount()) > 0) {
            throw new ApprovalRequiredException(ApprovalReason.LARGE_TOTAL);
        }
    }
}
