package org.example.gatewayservice.ledger;

import java.util.List;

/** An object and not a bare array, so fields such as a total can be added without breaking clients. */
public record BalanceListResponse(List<BalanceResponse> balances) {
}
