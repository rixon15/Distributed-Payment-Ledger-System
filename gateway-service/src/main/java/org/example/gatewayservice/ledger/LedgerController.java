package org.example.gatewayservice.ledger;

import lombok.RequiredArgsConstructor;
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

@RestController
@RequestMapping("/v1")
@RequiredArgsConstructor
public class LedgerController {

    private final LedgerServiceGrpc.LedgerServiceBlockingStub ledgerServiceStub;

    @GetMapping(value = "/balance", params = "currency")
    public BalanceResponse getBalance(@RequestParam CurrencyType currency) {
        Balance balance = ledgerServiceStub.getBalance(GetBalanceRequest.newBuilder()
                .setCurrency(currency)
                .build());

        return toResponse(balance);
    }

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
