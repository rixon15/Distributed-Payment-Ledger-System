package com.openfashion.ledgerservice.grpc;

import com.openfashion.ledgerservice.core.exceptions.AccountNotFoundException;
import com.openfashion.ledgerservice.dto.AccountBalance;
import com.openfashion.ledgerservice.model.Account;
import com.openfashion.ledgerservice.model.AccountStatus;
import com.openfashion.ledgerservice.model.CurrencyType;
import com.openfashion.ledgerservice.service.BalanceQueryService;
import io.grpc.ManagedChannel;
import io.grpc.Metadata;
import io.grpc.Server;
import io.grpc.ServerInterceptors;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.inprocess.InProcessChannelBuilder;
import io.grpc.inprocess.InProcessServerBuilder;
import io.grpc.stub.MetadataUtils;
import jakarta.persistence.PersistenceException;
import org.example.grpc.ledger.Balance;
import org.example.grpc.ledger.GetBalanceRequest;
import org.example.grpc.ledger.LedgerServiceGrpc;
import org.example.grpcauth.AuthenticatedPrincipal;
import org.example.grpcauth.JwtAuthServerInterceptor;
import org.example.grpcauth.JwtTokenVerifier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.grpc.server.exception.GrpcExceptionHandlerInterceptor;
import org.springframework.orm.jpa.JpaSystemException;

import java.math.BigDecimal;
import java.sql.SQLException;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static org.mockito.Mockito.*;

/** Real interceptors and stubs, in process. Token verification itself is the auth-starter's to test. */
@ExtendWith(OutputCaptureExtension.class)
class LedgerServiceGrpcImplUnitTest {

    private static final UUID USER_ID = UUID.randomUUID();

    private final BalanceQueryService balanceQueryService = mock(BalanceQueryService.class);

    private Server server;
    private ManagedChannel channel;
    private LedgerServiceGrpc.LedgerServiceBlockingStub stub;

    @BeforeEach
    void setUp() throws Exception {
        JwtTokenVerifier verifier = mock(JwtTokenVerifier.class);
        when(verifier.verify("user-token")).thenReturn(new AuthenticatedPrincipal(USER_ID.toString(),
                Set.of("ledger-service"), Set.of(), "jti", Instant.now(), Instant.now().plusSeconds(60), null, List.of()));

        String serverName = InProcessServerBuilder.generateName();
        server = InProcessServerBuilder.forName(serverName)
                .directExecutor()
                // The last interceptor listed runs first
                .addService(ServerInterceptors.intercept(new LedgerServiceGrpcImpl(balanceQueryService),
                        new JwtAuthServerInterceptor(verifier, Set.of()),
                        new GrpcExceptionHandlerInterceptor(new LedgerGrpcExceptionHandler())))
                .build()
                .start();
        channel = InProcessChannelBuilder.forName(serverName).directExecutor().build();

        Metadata headers = new Metadata();
        headers.put(Metadata.Key.of("authorization", Metadata.ASCII_STRING_MARSHALLER), "Bearer user-token");
        stub = LedgerServiceGrpc.newBlockingStub(channel)
                .withInterceptors(MetadataUtils.newAttachHeadersInterceptor(headers));
    }

    @AfterEach
    void tearDown() throws InterruptedException {
        channel.shutdownNow().awaitTermination(5, TimeUnit.SECONDS);
        server.shutdownNow().awaitTermination(5, TimeUnit.SECONDS);
    }

    @Test
    void getBalance_returnsCallersBalance_evenWhenFrozen() {
        Account account = new Account();
        account.setId(UUID.randomUUID());
        account.setCurrency(CurrencyType.EUR);
        account.setStatus(AccountStatus.FROZEN);
        account.setUpdatedAt(Instant.ofEpochSecond(1_700_000_000, 5));
        when(balanceQueryService.getBalance(USER_ID, CurrencyType.EUR))
                .thenReturn(new AccountBalance(account, new BigDecimal("12.3400")));

        Balance balance = getBalance(org.example.grpc.common.CurrencyType.EUR);

        assertThat(balance.getAccountId()).isEqualTo(account.getId().toString());
        assertThat(balance.getBalance().getAmount()).isEqualTo("12.3400");
        assertThat(balance.getBalance().getCurrency()).isEqualTo(org.example.grpc.common.CurrencyType.EUR);
        assertThat(balance.getStatus()).isEqualTo(org.example.grpc.ledger.AccountStatus.FROZEN);
        assertThat(balance.getUpdatedAt().getSeconds()).isEqualTo(1_700_000_000);
    }

    @Test
    void getBalance_isNotFound_withoutNamingTheUser() {
        when(balanceQueryService.getBalance(any(), any())).thenThrow(new AccountNotFoundException(USER_ID));

        Status status = failureOf(org.example.grpc.common.CurrencyType.USD);

        assertThat(status.getCode()).isEqualTo(Status.Code.NOT_FOUND);
        assertThat(status.getDescription()).doesNotContain(USER_ID.toString());
    }

    @Test
    void getBalance_isUnavailable_whenRedisIsDown() {
        when(balanceQueryService.getBalance(any(), any())).thenThrow(new RedisConnectionFailureException("10.0.0.7"));

        Status status = failureOf(org.example.grpc.common.CurrencyType.USD);

        assertThat(status.getCode()).isEqualTo(Status.Code.UNAVAILABLE);
        assertThat(status.getDescription()).doesNotContain("10.0.0.7");
    }

    @Test
    void getBalance_isUnavailable_whenPostgresShutsDownMidQuery() {
        when(balanceQueryService.getBalance(any(), any())).thenThrow(sqlFailure("57P01"));

        assertThat(failureOf(org.example.grpc.common.CurrencyType.USD).getCode()).isEqualTo(Status.Code.UNAVAILABLE);
    }

    @Test
    void getBalance_logsAnSqlBug_andDoesNotReportItAsAnOutage(CapturedOutput output) {
        when(balanceQueryService.getBalance(any(), any())).thenThrow(sqlFailure("42703"));

        Status status = failureOf(org.example.grpc.common.CurrencyType.USD);

        assertThat(status.getCode()).isEqualTo(Status.Code.UNKNOWN);
        assertThat(status.getDescription()).isNull();
        assertThat(output).contains("Unexpected failure while serving a gRPC call", "JpaSystemException");
    }

    @Test
    void getBalance_doesNotLogARefusalAsAnUnexpectedFailure(CapturedOutput output) {
        when(balanceQueryService.getBalance(any(), any()))
                .thenThrow(Status.PERMISSION_DENIED.asRuntimeException());

        assertThat(failureOf(org.example.grpc.common.CurrencyType.USD).getCode())
                .isEqualTo(Status.Code.PERMISSION_DENIED);
        assertThat(output).doesNotContain("Unexpected failure");
    }

    @Test
    void getBalance_isInvalidArgument_whenCurrencyMissing() {
        Status status = failureOf(org.example.grpc.common.CurrencyType.CURRENCY_TYPE_UNSPECIFIED);

        assertThat(status.getCode()).isEqualTo(Status.Code.INVALID_ARGUMENT);
        verifyNoInteractions(balanceQueryService);
    }

    private static JpaSystemException sqlFailure(String sqlState) {
        return new JpaSystemException(new PersistenceException(new SQLException("failed", sqlState)));
    }

    private Balance getBalance(org.example.grpc.common.CurrencyType currency) {
        return stub.getBalance(GetBalanceRequest.newBuilder().setCurrency(currency).build());
    }

    private Status failureOf(org.example.grpc.common.CurrencyType currency) {
        return catchThrowableOfType(StatusRuntimeException.class, () -> getBalance(currency)).getStatus();
    }
}
