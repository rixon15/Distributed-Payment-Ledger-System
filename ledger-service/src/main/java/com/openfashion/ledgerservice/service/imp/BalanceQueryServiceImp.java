package com.openfashion.ledgerservice.service.imp;

import com.openfashion.ledgerservice.core.exceptions.AccountNotFoundException;
import com.openfashion.ledgerservice.dto.AccountBalance;
import com.openfashion.ledgerservice.model.Account;
import com.openfashion.ledgerservice.model.CurrencyType;
import com.openfashion.ledgerservice.repository.AccountRepository;
import com.openfashion.ledgerservice.service.BalanceQueryService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.util.UUID;

/**
 * Takes the account's identity and status from Postgres, and its amount from Redis.
 */
@Service
@RequiredArgsConstructor
public class BalanceQueryServiceImp implements BalanceQueryService {

    private final AccountRepository accountRepository;
    private final RedisBalanceReader redisBalanceReader;

    @Override
    public AccountBalance getBalance(UUID userId, CurrencyType currency) {
        Account account = accountRepository.findByUserIdAndCurrency(userId, currency)
                .orElseThrow(() -> new AccountNotFoundException(userId));

        return new AccountBalance(account, redisBalanceReader.read(account));
    }

}
