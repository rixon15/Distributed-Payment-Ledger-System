package org.example.paymentservice.service.strategy;

import lombok.extern.slf4j.Slf4j;
import org.example.paymentservice.dto.PaymentRequest;
import org.example.paymentservice.model.Payment;
import org.example.paymentservice.model.PaymentType;
import org.example.paymentservice.repository.PaymentRepository;
import org.example.paymentservice.service.OutboxService;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.ObjectMapper;

/**
 * Strategy for external deposits.
 *
 * <p>Calls bank simulation API and marks payment as AUTHORIZED on approval or FAILED when the bank declines. Without a
 * clear answer the user may have been charged, so the payment stays PENDING until recovery gets one.
 */
@Component
@Slf4j
public class DepositStrategy extends PaymentStrategy {

    private final String bankUrl;

    public DepositStrategy(PaymentRepository paymentRepository,
                           ObjectMapper objectMapper, TransactionTemplate tx,
                           RestClient restClient,
                           @Value("${app.bank.url}") String bankUrl, OutboxService outboxService) {
        super(paymentRepository, objectMapper, tx, restClient, outboxService);
        this.bankUrl = bankUrl;
    }


    /**
     * Supports DEPOSIT payment type.
     */
    @Override
    public boolean supports(PaymentType type) {
        return type == PaymentType.DEPOSIT;
    }

    /**
     * Charges the user through the bank, or finds out what happened if that was already tried.
     */
    @Override
    public void execute(Payment payment, PaymentRequest request) {
        if (payment.isBankStepStarted()) {
            askBankForOutcome(payment, bankUrl);
            return;
        }

        log.info("Initiating Deposit for user: {}", payment.getUserId());

        payment.setBankStepStarted(true);
        requestBankPayment(paymentRepository.save(payment), bankUrl);
    }

    @Override
    protected String bankAccountOf(Payment payment) {
        return "src_card_" + payment.getUserId(); // Mocked source account token
    }
}
