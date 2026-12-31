package org.example.gatewayservice.ledger;

import com.fasterxml.jackson.annotation.JsonInclude;
import org.jspecify.annotations.Nullable;

import java.time.Instant;

@JsonInclude(JsonInclude.Include.NON_NULL)
public record BalanceResponse(
        String accountId,
        String currency,
        String amount,
        String status,
        @Nullable Instant updatedAt
) {
}
