package org.example.gatewayservice.ledger;

import io.swagger.v3.oas.annotations.Hidden;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.enums.ParameterIn;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import lombok.RequiredArgsConstructor;
import org.example.gatewayservice.core.openapi.CommonErrors;
import org.example.gatewayservice.core.openapi.Problem;
import org.example.grpc.common.CurrencyType;
import org.example.grpc.ledger.Balance;
import org.example.grpc.ledger.GetBalanceRequest;
import org.example.grpc.ledger.LedgerServiceGrpc;
import org.example.grpc.ledger.ListBalanceRequest;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;

@CommonErrors
@RestController
@RequestMapping("/v1")
@RequiredArgsConstructor
public class LedgerController {

    private final LedgerServiceGrpc.LedgerServiceBlockingStub ledgerServiceStub;

    // One path in openapi.yaml can only have one GET, so listBalances describes both
    @Hidden
    @GetMapping(value = "/balance", params = "currency")
    public BalanceResponse getBalance(@RequestParam Currency currency) {
        Balance balance = ledgerServiceStub.getBalance(GetBalanceRequest.newBuilder()
                .setCurrency(CurrencyType.valueOf(currency.name()))
                .build());

        return toResponse(balance);
    }

    @Operation(summary = "The caller's balance in one currency, or in all of them", parameters = @Parameter(
            in = ParameterIn.QUERY, name = "currency", schema = @Schema(implementation = Currency.class),
            description = "Without it the answer is a list of every account, closed ones included"))
    @ApiResponse(responseCode = "200", description = "One account, or the list if no currency was given",
            content = @Content(mediaType = "application/json",
                    schema = @Schema(oneOf = {BalanceResponse.class, BalanceListResponse.class})))
    @ApiResponse(responseCode = "404", description = "The caller has no such account", content = @Content(
            mediaType = "application/problem+json", schema = @Schema(implementation = Problem.class)))
    @GetMapping(value = "/balance", params = "!currency")
    public BalanceListResponse listBalances() {
        return new BalanceListResponse(ledgerServiceStub.listBalances(ListBalanceRequest.getDefaultInstance())
                .getBalancesList().stream()
                .map(this::toResponse)
                .toList());
    }

    private BalanceResponse toResponse(Balance balance) {
        return new BalanceResponse(
                balance.getAccountId(),
                balance.getBalance().getCurrency().name(),
                balance.getBalance().getAmount(),
                balance.getStatus().name(),
                balance.hasUpdatedAt()
                        ? Instant.ofEpochSecond(balance.getUpdatedAt().getSeconds(), balance.getUpdatedAt().getNanos())
                        : null
        );
    }
}
