package com.openfashion.ledgerservice.dto;

import com.openfashion.ledgerservice.model.Account;

import java.math.BigDecimal;

/**
 * @param account the account as persisted; its own {@code balance} can lag behind {@code amount}
 * @param amount  current balance, including accepted changes that are not in Postgres yet
 */
public record AccountBalance(Account account, BigDecimal amount) {
}
