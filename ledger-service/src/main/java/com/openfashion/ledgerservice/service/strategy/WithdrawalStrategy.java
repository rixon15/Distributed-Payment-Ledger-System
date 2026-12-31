package com.openfashion.ledgerservice.service.strategy;

import com.openfashion.ledgerservice.core.exceptions.MissingReserveException;
import com.openfashion.ledgerservice.dto.TransactionRequest;
import com.openfashion.ledgerservice.dto.event.TransactionInitiatedEvent;
import com.openfashion.ledgerservice.dto.event.TransactionPayload;
import com.openfashion.ledgerservice.model.CurrencyType;
import com.openfashion.ledgerservice.model.TransactionStatus;
import com.openfashion.ledgerservice.model.TransactionType;
import com.openfashion.ledgerservice.repository.AccountRepository;
import com.openfashion.ledgerservice.repository.TransactionRepository;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;


/**
 * Maps withdrawal lifecycle events into reserve/settle/release ledger legs.
 *
 * <p>Status-driven mapping:
 * PENDING -> WITHDRAWAL_RESERVE,
 * POSTED -> WITHDRAWAL_SETTLE,
 * FAILED -> WITHDRAWAL_RELEASE.
 */
@Component
@Slf4j
public class WithdrawalStrategy extends LedgerStrategy {

    private final TransactionRepository transactionRepository;

    public WithdrawalStrategy(AccountRepository accountRepository, TransactionRepository transactionRepository) {
        super(accountRepository);
        this.transactionRepository = transactionRepository;
    }


    /**
     * Supports {@code WITHDRAWAL} inbound type.
     */
    @Override
    public boolean supports(TransactionType transactionType) {
        return transactionType == TransactionType.WITHDRAWAL;
    }

    @Override
    protected TransactionType resolveTransactonType(TransactionInitiatedEvent event) {
        return switch (event.payload().status()) {
            case PENDING -> TransactionType.WITHDRAWAL_RESERVE;
            case POSTED -> TransactionType.WITHDRAWAL_SETTLE;
            case REJECTED_VALIDATION, REJECTED_INACTIVE, REJECTED_NSF, REJECTED_RISK, FAILED ->
                    TransactionType.WITHDRAWAL_RELEASE;
            default -> throw new IllegalArgumentException("Unknown status for withdrawal: " + event.payload().status());
        };
    }

    @Override
    public boolean isValidTransaction(TransactionInitiatedEvent event) {
        return event.payload().senderId() != null &&
                event.payload().receiverId() != null &&
                event.payload().receiverId().equals(event.payload().senderId()) &&
                event.payload().amount() != null &&
                event.payload().amount().compareTo(BigDecimal.ZERO) > 0;
    }

    /**
     * Converts withdrawal payload status into a concrete posting leg and resolves accounts:
     * reserve: user -> PENDING_WITHDRAWAL,
     * settle: PENDING_WITHDRAWAL -> WORLD_LIQUIDITY,
     * release: PENDING_WITHDRAWAL -> user, only if the reserve was posted. Otherwise it would pay the user out of
     * other users' reserved funds. Events of one user are consumed in order, so the reserve is in Postgres by then.
     */
    @Override
    public TransactionRequest mapToRequest(TransactionInitiatedEvent event) {

        TransactionPayload payload = event.payload();
        CurrencyType currencyType = payload.currency();

        TransactionRequest request = new TransactionRequest();
        request.setReferenceId(event.referenceId());
        request.setAmount(payload.amount());
        request.setCurrency(payload.currency());
        request.setSenderId(payload.senderId());
        request.setReceiverId(payload.receiverId());

        switch (payload.status()) {
            case PENDING -> {
                log.info("Mapping Withdrawal Reserve Phase for {}", event.referenceId());
                request.setType(TransactionType.WITHDRAWAL_RESERVE);
                request.setDebitAccountId(resolveUserAccount(payload.senderId(), currencyType));
                request.setCreditAccountId(resolveSystemAccount(PENDING_WITHDRAWAL_ACC, currencyType));
            }
            case POSTED -> {
                log.info("Mapping Withdrawal Settle Phase for {}", event.referenceId());
                request.setType(TransactionType.WITHDRAWAL_SETTLE);
                request.setDebitAccountId(resolveSystemAccount(PENDING_WITHDRAWAL_ACC, currencyType));
                request.setCreditAccountId(resolveSystemAccount(WORLD_LIQUIDITY_ACC, currencyType));
            }
            case FAILED -> {
                log.info("Mapping Withdrawal Release Phase for {}", event.referenceId());
                transactionRepository.findByReferenceIdAndType(event.referenceId(), TransactionType.WITHDRAWAL_RESERVE)
                        .filter(reserve -> reserve.getStatus() == TransactionStatus.POSTED)
                        .orElseThrow(() -> new MissingReserveException(event.referenceId()));
                request.setType(TransactionType.WITHDRAWAL_RELEASE);
                request.setDebitAccountId(resolveSystemAccount(PENDING_WITHDRAWAL_ACC, currencyType));
                request.setCreditAccountId(resolveUserAccount(payload.senderId(), currencyType));
            }
            default -> throw new IllegalArgumentException("Unknown withdrawal status: " + payload.status());
        }

        return request;
    }

}
