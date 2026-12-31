package com.openfashion.ledgerservice.grpc;

import com.google.protobuf.Timestamp;
import com.openfashion.ledgerservice.dto.AccountBalance;
import com.openfashion.ledgerservice.model.Account;
import com.openfashion.ledgerservice.service.BalanceQueryService;
import io.grpc.Status;
import io.grpc.stub.StreamObserver;
import lombok.RequiredArgsConstructor;
import org.example.grpc.common.CurrencyType;
import org.example.grpc.common.Money;
import org.example.grpc.ledger.*;
import org.example.grpcauth.GrpcAuthContext;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.UUID;

/**
 * gRPC entry point for the ledger's queries.
 *
 * <p>Whose data is returned always comes from the verified token, never from the request, so a caller cannot ask for
 * someone else's.
 */
@Service
@RequiredArgsConstructor
public class LedgerServiceGrpcImpl extends LedgerServiceGrpc.LedgerServiceImplBase {

    private final BalanceQueryService balanceQueryService;

    @Override
    public void getBalance(GetBalanceRequest request, StreamObserver<Balance> responseObserver) {
        UUID userId = callerId();
        AccountBalance balance = balanceQueryService.getBalance(userId, toModel(request.getCurrency()));

        responseObserver.onNext(toProto(balance));
        responseObserver.onCompleted();
    }

    @Override
    public void listBalances(ListBalanceRequest request, StreamObserver<ListBalanceResponse> responseObserver) {
        ListBalanceResponse.Builder response = ListBalanceResponse.newBuilder();
        balanceQueryService.listBalances(callerId()).forEach(balance -> response.addBalances(toProto(balance)));

        responseObserver.onNext(response.build());
        responseObserver.onCompleted();
    }

    @Override
    public void getStatement(GetStatementRequest request, StreamObserver<GetStatementResponse> responseObserver) {
        responseObserver.onError(Status.UNIMPLEMENTED.withDescription("getStatement not yet implemented").asRuntimeException());
    }

    @Override
    public void getTransaction(GetTransactionRequest request, StreamObserver<TransactionDetail> responseObserver) {
        responseObserver.onError(Status.UNIMPLEMENTED.withDescription("getTransaction not yet implemented").asRuntimeException());
    }

    private static UUID callerId() {
        return UUID.fromString(GrpcAuthContext.requirePrincipal().subject());
    }

    private static com.openfashion.ledgerservice.model.CurrencyType toModel(CurrencyType currency) {
        return switch (currency) {
            case USD -> com.openfashion.ledgerservice.model.CurrencyType.USD;
            case EUR -> com.openfashion.ledgerservice.model.CurrencyType.EUR;
            case RON -> com.openfashion.ledgerservice.model.CurrencyType.RON;
            case CURRENCY_TYPE_UNSPECIFIED, UNRECOGNIZED -> throw Status.INVALID_ARGUMENT
                    .withDescription("currency must be a supported currency").asRuntimeException();
        };
    }

    private static Balance toProto(AccountBalance balance) {
        Account account = balance.account();

        Balance.Builder builder = Balance.newBuilder()
                .setAccountId(account.getId().toString())
                .setBalance(Money.newBuilder()
                        .setCurrency(CurrencyType.valueOf(account.getCurrency().name()))
                        .setAmount(balance.amount().toPlainString()))
                .setStatus(AccountStatus.valueOf(account.getStatus().name()));

        // Null for accounts inserted by SQL
        Instant updatedAt = account.getUpdatedAt();
        if (updatedAt != null) {
            builder.setUpdatedAt(Timestamp.newBuilder()
                    .setSeconds(updatedAt.getEpochSecond())
                    .setNanos(updatedAt.getNano()));
        }

        return builder.build();
    }
}
