package com.openfashion.ledgerservice.service;

import com.openfashion.ledgerservice.dto.AccountBalance;
import com.openfashion.ledgerservice.model.CurrencyType;

import java.util.List;
import java.util.UUID;

/**
 * Read side of the ledger's balances.
 */
public interface BalanceQueryService {

    /**
     * Returns the user's balance in one currency, whatever the account's status.
     *
     * <p>Fails when Redis is unavailable instead of falling back to Postgres, whose older figure would make the
     * balance appear to jump.
     *
     * @throws com.openfashion.ledgerservice.core.exceptions.AccountNotFoundException
     * when the user has no account in that currency
     */
    AccountBalance getBalance(UUID userId, CurrencyType currency);

    /**
     * Returns all of the user's balances ordered by currency, closed accounts included. Availability is handled as in
     * {@link #getBalance}.
     *
     * @throws com.openfashion.ledgerservice.core.exceptions.AccountNotFoundException
     * when the user has no account at all
     */
    List<AccountBalance> listBalances(UUID userId);

}
