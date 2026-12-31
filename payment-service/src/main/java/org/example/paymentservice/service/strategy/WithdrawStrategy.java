package org.example.paymentservice.service.strategy;

import lombok.extern.slf4j.Slf4j;
import org.example.paymentservice.dto.PaymentRequest;
import org.example.paymentservice.model.Payment;
import org.example.paymentservice.model.PaymentStatus;
import org.example.paymentservice.model.PaymentType;
import org.example.paymentservice.repository.PaymentRepository;
import org.example.paymentservice.service.OutboxService;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.ObjectMapper;

/**
 * Strategy for withdrawal lifecycle orchestration.
 *
 * <p>Initial execution emits pending reserve intent; final authorization/failure
 * is decided later from ledger response + bank reconciliation.
 */
@Component
@Slf4j
public class WithdrawStrategy extends PaymentStrategy {

    private final String bankUrl;

    public WithdrawStrategy(PaymentRepository paymentRepository,
                            ObjectMapper objectMapper, TransactionTemplate tx, RestClient restClient,
                            @Value("${app.bank.url}") String bankUrl, OutboxService outboxService) {
        super(paymentRepository, objectMapper, tx, restClient, outboxService);
        this.bankUrl = bankUrl;
    }

    /**
     * Supports WITHDRAWAL payment type.
     */
    @Override
    public boolean supports(PaymentType type) {
        return type == PaymentType.WITHDRAWAL;
    }

    /**
     * Asks the ledger to reserve the funds, or continues with the bank if they already were. Recovery may ask for the
     * reserve again: the ledger applies it once.
     */
    @Override
    public void execute(Payment payment, PaymentRequest request) {
        if (payment.isBankStepStarted()) {
            reconcilePaymentWithBank(payment);
            return;
        }

        payment.setReserveRequested(true);
        finalizeStatus(payment, PaymentStatus.PENDING, null);
    }

    /**
     * Pays the withdrawal out, unless the bank already has.
     */
    public void reconcilePaymentWithBank(Payment payment) {
        askBankForOutcome(payment, bankUrl);
    }
}
