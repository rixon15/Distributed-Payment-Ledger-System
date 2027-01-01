package org.example.paymentservice.service.velocity;

import lombok.RequiredArgsConstructor;
import org.example.paymentservice.core.exception.VelocityLimitExceededException;
import org.example.paymentservice.dto.PaymentRequest;
import org.example.paymentservice.model.CurrencyType;
import org.example.paymentservice.model.PaymentType;
import org.example.paymentservice.repository.PaymentRepository;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.UUID;

/**
 * Limits what someone can do with a stolen session: how often it can pay, how much in total, and how much to a
 * receiver the user hasn't paid before.
 *
 * <p>Lives here and not in the gateway, so that the limits hold even if the gateway is compromised.
 */
@Component
@RequiredArgsConstructor
public class VelocityLimiter {

    private final PaymentRepository paymentRepository;
    private final VelocityLimitProperties limits;

    /** Deposits are free: they bring money in, and always from the user's own bank account. */
    public boolean appliesTo(PaymentType type) {
        return type != PaymentType.DEPOSIT;
    }

    /**
     * Makes this user's other payments wait until the current transaction ends. Without it, several requests at once
     * would all see the same "one left" and all go through.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void lock(UUID userId) {
        paymentRepository.lockUser(userId.toString());
    }

    /**
     * Must run in the transaction that called {@link #lock} and goes on to insert the payment.
     *
     * @throws VelocityLimitExceededException if the payment would exceed a limit
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void check(UUID userId, PaymentRequest request) {
        LocalDateTime now = LocalDateTime.now();
        CurrencyType currency = CurrencyType.valueOf(request.currency());

        // Failed ones count here: many refusals in a row is what trying out a stolen session looks like
        if (paymentRepository.countOutgoingSince(userId, now.minus(limits.paymentsWindow())) >= limits.maxPayments()) {
            throw new VelocityLimitExceededException(VelocityLimit.PAYMENT_COUNT);
        }

        BigDecimal total = paymentRepository.sumOutgoingSince(userId, currency, now.minus(limits.amountWindow()));
        if (total.add(request.amount()).compareTo(limits.maxAmount()) > 0) {
            throw new VelocityLimitExceededException(VelocityLimit.TOTAL_AMOUNT);
        }

        if (request.type() == PaymentType.TRANSFER) {
            checkReceiver(userId, request, currency);
        }
    }

    /** Whether a transfer to them completed long enough ago for the user to have noticed one they didn't make. */
    public boolean isKnownReceiver(UUID userId, UUID receiverId) {
        return paymentRepository.hasCompletedTransferBefore(
                userId, receiverId, LocalDateTime.now().minus(limits.newReceiverPeriod()));
    }

    private void checkReceiver(UUID userId, PaymentRequest request, CurrencyType currency) {
        if (isKnownReceiver(userId, request.receiverId())) {
            return;
        }

        BigDecimal total = paymentRepository.sumTransfersTo(userId, request.receiverId(), currency);
        if (total.add(request.amount()).compareTo(limits.newReceiverMaxAmount()) > 0) {
            throw new VelocityLimitExceededException(VelocityLimit.NEW_RECEIVER);
        }
    }
}
