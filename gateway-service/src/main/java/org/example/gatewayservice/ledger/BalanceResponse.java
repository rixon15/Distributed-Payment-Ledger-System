package org.example.gatewayservice.ledger;

import org.jspecify.annotations.Nullable;

import java.time.Instant;

public record BalanceResponse(
        String accountId,
        String currency,
        String amount,
        String status,
        @Nullable Instant updatedAt
) {
}
