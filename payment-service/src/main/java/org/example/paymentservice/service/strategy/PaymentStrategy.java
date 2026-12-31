package org.example.paymentservice.service.strategy;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.example.paymentservice.dto.PaymentRequest;
import org.example.paymentservice.dto.event.*;
import org.example.paymentservice.model.*;
import org.example.paymentservice.repository.PaymentRepository;
import org.example.paymentservice.service.OutboxService;
import org.example.paymentservice.simulator.bank.dto.BankPaymentRequest;
import org.example.paymentservice.simulator.bank.dto.BankPaymentResponse;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.ObjectMapper;

import java.util.UUID;

/**
 * Base strategy for payment-type-specific execution and outbox publishing.
 *
 * <p>Implementations define how a payment type reaches AUTHORIZED/FAILED and how
 * status transitions produce ledger-facing outbox events.
 */

@Slf4j
@RequiredArgsConstructor
public abstract class PaymentStrategy {

    protected final PaymentRepository paymentRepository;
    protected final ObjectMapper objectMapper;
    protected final TransactionTemplate tx;
    protected final RestClient restClient;
    private final OutboxService outboxService;


    /**
     * Returns whether this strategy handles the given payment type.
     */
    public abstract boolean supports(PaymentType type);

    /**
     * Executes business logic for a payment request.
     */
    public abstract void execute(Payment payment, PaymentRequest request);

    /**
     * Marks payment failed because of the bank. Only a withdrawal tells the ledger, which then releases the reserved
     * funds. For every other type the ledger has not heard of the payment yet, so there is nothing to undo.
     */
    protected void handleFailure(Payment payment, String internalReason, String userMessage) {
        log.warn("Payment {} failed: {}", payment.getId(), internalReason);

        tx.executeWithoutResult(_ -> {
            payment.setStatus(PaymentStatus.FAILED);
            payment.setFailureReason(FailureReason.DECLINED_BY_BANK);
            payment.setErrorMessage(internalReason);
            paymentRepository.save(payment);

            if (payment.getType() == PaymentType.WITHDRAWAL) {
                outboxService.saveOutboxEvent(payment, TransactionStatus.FAILED, userMessage);
            }
        });
    }

    /**
     * Finalizes payment status and emits corresponding outbox event.
     */
    protected void finalizeStatus(Payment payment, PaymentStatus status, UUID externalId) {
        tx.executeWithoutResult(_ -> {
            payment.setStatus(status);
            payment.setExternalTransactionId(externalId != null ? externalId.toString() : null);
            paymentRepository.save(payment);

            TransactionStatus ledgerStatus = switch (status) {
                case AUTHORIZED -> TransactionStatus.POSTED;
                case FAILED -> TransactionStatus.FAILED;
                default -> TransactionStatus.PENDING;
            };

            outboxService.saveOutboxEvent(payment, ledgerStatus, null);
        });
    }

    /**
     * Reconciliation helper that transitions payment based on bank status.
     *
     * <p>Only an explicit answer ends the payment. No answer (timeout, 5xx) says nothing about whether the bank paid,
     * so the payment is left as it is and {@code PaymentRecoveryScheduler} asks again. That is safe because the bank
     * deduplicates on the payment id.
     */
    protected void reconcileWithBank(Payment payment, BankPaymentResponse bankResult, String bankUrl, int retryCount) {
        if (bankResult == null) {
            log.error("No answer from the bank for payment {}. Outcome unknown, recovery will ask again.", payment.getId());
            return;
        }

        switch (bankResult.status()) {
            case APPROVED -> {
                log.info("Bank Status SUCCESS: Finalizing payment {} as AUTHORIZED", payment.getId());
                finalizeStatus(payment, PaymentStatus.AUTHORIZED, bankResult.transactionId());
            }
            case DECLINED -> {
                log.warn("Bank Status DECLINED: Failing payment {}", payment.getId());
                handleFailure(payment, "Bank Declined: " + bankResult.reasonCode(), bankResult.reasonCode());
            }
            case PENDING ->
                    log.info("Bank Status PENDING: No action taken for {}. Will retry inquiry.", payment.getId());
            case NOT_FOUND -> {

                if (retryCount > 3) {
                    // It keeps saying so right after being asked to pay, which makes no sense and so proves nothing
                    log.error("Max retries reached for payment {}. Bank stuck in NOT_FOUND, recovery will ask again.",
                            payment.getId());
                    return;
                }

                log.info("Bank Status NOT_FOUND: Proceeding with fresh execution for {}", payment.getId());
                // This is the only state where we actually call the POST /pay endpoint
                executeNewPayment(payment, bankUrl, retryCount + 1);
            }

        }
    }

    protected void reconcileWithBank(Payment payment, BankPaymentResponse bankResult, String bankUrl) {
        reconcileWithBank(payment, bankResult, bankUrl, 0);
    }

    /**
     * Continues a payment whose bank step has started: finds out what the bank did, and asks it to pay only if it has
     * never heard of the payment. Any failure leaves the payment for the next recovery run.
     */
    protected void askBankForOutcome(Payment payment, String bankUrl) {
        try {
            BankPaymentResponse outcome = restClient.get()
                    .uri(bankUrl + "/status/" + payment.getId())
                    .retrieve()
                    .body(BankPaymentResponse.class);

            reconcileWithBank(payment, outcome, bankUrl);
        } catch (Exception e) {
            log.error("Reconciliation inquiry failed for payment {}. Retrying later.", payment.getId(), e);
        }
    }

    /**
     * The user's account or card as the bank knows it.
     */
    protected String bankAccountOf(Payment payment) {
        return "EXT-ACCT-" + payment.getUserId();
    }

    /**
     * Asks the bank to move the money. Repeating this is safe, because the payment id identifies it.
     */
    protected void requestBankPayment(Payment payment, String bankUrl) {
        executeNewPayment(payment, bankUrl, 1);
    }

    private void executeNewPayment(Payment payment, String bankUrl, int retryCount) {
        BankPaymentRequest bankRequest = new BankPaymentRequest(
                payment.getId(),
                bankAccountOf(payment),
                payment.getAmount(),
                payment.getCurrency().getCode()
        );

        try {
            BankPaymentResponse response = restClient.post()
                    .uri(bankUrl + "/pay")
                    .body(bankRequest)
                    .retrieve()
                    .body(BankPaymentResponse.class);

            // After the POST, we use the same reconciliation logic
            reconcileWithBank(payment, response, bankUrl, retryCount);
        } catch (Exception e) {
            log.error("POST /pay failed for payment {}. Outcome unknown, recovery will ask again.", payment.getId(), e);
        }
    }
}
