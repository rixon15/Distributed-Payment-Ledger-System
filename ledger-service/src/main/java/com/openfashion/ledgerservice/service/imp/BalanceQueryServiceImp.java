package com.openfashion.ledgerservice.service.imp;

import com.openfashion.ledgerservice.core.exceptions.AccountNotFoundException;
import com.openfashion.ledgerservice.dto.AccountBalance;
import com.openfashion.ledgerservice.model.Account;
import com.openfashion.ledgerservice.model.CurrencyType;
import com.openfashion.ledgerservice.repository.AccountRepository;
import com.openfashion.ledgerservice.service.BalanceQueryService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Takes an account's identity and status from Postgres, and its amount from Redis.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class BalanceQueryServiceImp implements BalanceQueryService {

    private final AccountRepository accountRepository;
    private final RedisBalanceReader redisBalanceReader;

    @Override
    public AccountBalance getBalance(UUID userId, CurrencyType currency) {
        Account account = accountRepository.findByUserIdAndCurrency(userId, currency)
                .orElseThrow(() -> new AccountNotFoundException(userId));

        return withAmounts(List.of(account)).getFirst();
    }

    @Override
    public List<AccountBalance> listBalances(UUID userId) {
        List<Account> accounts = accountRepository.findByUserIdOrderByCurrency(userId);

        if (accounts.isEmpty()) {
            // Every registered user should own at least one account, so this points at a failed account opening
            log.warn("User {} has no ledger account", userId);
            throw new AccountNotFoundException(userId);
        }

        return withAmounts(accounts);
    }

    private List<AccountBalance> withAmounts(List<Account> accounts) {
        Map<UUID, BigDecimal> amounts = redisBalanceReader.read(accounts);

        return accounts.stream()
                .map(account -> new AccountBalance(account, amounts.get(account.getId())))
                .toList();
    }

}
