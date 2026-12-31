package com.openfashion.ledgerservice.integration.grpc;

import com.nimbusds.jose.JOSEObjectType;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import com.openfashion.ledgerservice.dto.TransactionRequest;
import com.openfashion.ledgerservice.integration.base.AbstractIntegrationTest;
import com.openfashion.ledgerservice.model.Account;
import com.openfashion.ledgerservice.model.AccountStatus;
import com.openfashion.ledgerservice.model.AccountType;
import com.openfashion.ledgerservice.model.CurrencyType;
import com.openfashion.ledgerservice.model.TransactionType;
import com.openfashion.ledgerservice.repository.AccountRepository;
import com.openfashion.ledgerservice.scheduler.RedisProcessor;
import com.openfashion.ledgerservice.service.LedgerBatchService;
import com.openfashion.ledgerservice.service.RedisService;
import com.sun.net.httpserver.HttpServer;
import io.grpc.ManagedChannel;
import io.grpc.ManagedChannelBuilder;
import io.grpc.Metadata;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.stub.MetadataUtils;
import org.example.grpc.ledger.Balance;
import org.example.grpc.ledger.GetBalanceRequest;
import org.example.grpc.ledger.LedgerServiceGrpc;
import org.example.grpc.ledger.ListBalanceRequest;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.grpc.server.lifecycle.GrpcServerLifecycle;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import java.math.BigDecimal;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Date;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static org.assertj.core.api.Assertions.tuple;

/** Over a real port, with a real signed token, against real Postgres and Redis. */
@SpringBootTest(properties = "spring.grpc.server.port=0")
class BalanceQueryIntegrationTest extends AbstractIntegrationTest {

    private static final RSAKey SIGNING_KEY = signingKey();
    private static final HttpServer JWKS_SERVER = jwksServer();
    private static final String ISSUER = "http://localhost:" + JWKS_SERVER.getAddress().getPort();

    @Autowired private GrpcServerLifecycle grpcServer;
    @Autowired private AccountRepository accountRepository;
    @Autowired private RedisService redisService;
    @Autowired private LedgerBatchService ledgerBatchService;

    /** Silenced, so the tests decide when staged transactions are flushed. */
    @MockitoBean private RedisProcessor redisProcessor;

    private ManagedChannel channel;

    @DynamicPropertySource
    static void authProperties(DynamicPropertyRegistry registry) {
        registry.add("grpc.auth.issuer", () -> ISSUER);
        registry.add("grpc.auth.jwks-uri", () -> ISSUER + "/oauth2/jwks");
    }

    @BeforeEach
    void setUp() {
        channel = ManagedChannelBuilder.forAddress("localhost", grpcServer.getPort()).usePlaintext().build();
    }

    @AfterEach
    void tearDown() throws InterruptedException {
        channel.shutdownNow().awaitTermination(5, TimeUnit.SECONDS);
    }

    @AfterAll
    static void stopJwksServer() {
        JWKS_SERVER.stop(0);
    }

    @Test
    void showsAcceptedTransactionsBeforeAndAfterTheyReachPostgres() throws Exception {
        Account sender = createAccount("100.0000");
        Account receiver = createAccount("0.1000");
        // Neither account existed when the ledger started and warmed its cache
        assertThat(balanceOf(sender)).isEqualTo("100.0000");
        assertThat(balanceOf(receiver)).isEqualTo("0.1000");

        TransactionRequest transfer = transfer(sender, receiver, "30.2000");
        redisService.processBatchAtomic(List.of(transfer), UUID.randomUUID().toString());

        assertThat(postgresBalanceOf(sender)).isEqualByComparingTo("100");
        assertThat(balanceOf(sender)).isEqualTo("69.8000");
        assertThat(balanceOf(receiver)).isEqualTo("30.3000");

        ledgerBatchService.saveTransactions(List.of(transfer));

        assertThat(postgresBalanceOf(sender)).isEqualByComparingTo("69.8");
        assertThat(balanceOf(sender)).isEqualTo("69.8000");
        assertThat(balanceOf(receiver)).isEqualTo("30.3000");
    }

    @Test
    void listsOnlyTheCallersAccounts_closedOnesIncluded_withPendingChanges() throws Exception {
        UUID userId = UUID.randomUUID();
        Account usd = createAccount(userId, CurrencyType.USD, AccountStatus.ACTIVE, "50.0000");
        createAccount(userId, CurrencyType.EUR, AccountStatus.CLOSED, "0.0000");
        Account stranger = createAccount("1.0000");
        redisService.initializeSnapshotIfMissing(usd);
        redisService.processBatchAtomic(List.of(transfer(usd, stranger, "20.0000")), UUID.randomUUID().toString());

        List<Balance> balances = stub(token(userId, "ledger-service"))
                .listBalances(ListBalanceRequest.getDefaultInstance()).getBalancesList();

        assertThat(balances).extracting(b -> b.getBalance().getCurrency().name(), b -> b.getBalance().getAmount(),
                        b -> b.getStatus().name())
                .containsExactly(tuple("EUR", "0.0000", "CLOSED"), tuple("USD", "30.0000", "ACTIVE"));
    }

    @Test
    void listingIsNotFound_whenUserHasNoAccountAtAll() throws Exception {
        String token = token(UUID.randomUUID(), "ledger-service");

        StatusRuntimeException failure = catchThrowableOfType(StatusRuntimeException.class,
                () -> stub(token).listBalances(ListBalanceRequest.getDefaultInstance()));

        assertThat(failure.getStatus().getCode()).isEqualTo(Status.Code.NOT_FOUND);
    }

    @Test
    void isNotFound_whenUserHasNoAccountInThatCurrency() throws Exception {
        Account usdOnly = createAccount("10.0000");
        String token = token(usdOnly.getUserId(), "ledger-service");

        assertThat(failureOf(token, org.example.grpc.common.CurrencyType.EUR)).isEqualTo(Status.Code.NOT_FOUND);
    }

    @Test
    void isUnauthenticated_forTokenMintedForAnotherService() throws Exception {
        String token = token(createAccount("10.0000").getUserId(), "payment-service");

        assertThat(failureOf(token, org.example.grpc.common.CurrencyType.USD)).isEqualTo(Status.Code.UNAUTHENTICATED);
    }

    private String balanceOf(Account account) throws Exception {
        return stub(token(account.getUserId(), "ledger-service"))
                .getBalance(request(org.example.grpc.common.CurrencyType.USD)).getBalance().getAmount();
    }

    private Status.Code failureOf(String token, org.example.grpc.common.CurrencyType currency) {
        return catchThrowableOfType(StatusRuntimeException.class, () -> stub(token).getBalance(request(currency)))
                .getStatus().getCode();
    }

    private static GetBalanceRequest request(org.example.grpc.common.CurrencyType currency) {
        return GetBalanceRequest.newBuilder().setCurrency(currency).build();
    }

    private LedgerServiceGrpc.LedgerServiceBlockingStub stub(String token) {
        Metadata headers = new Metadata();
        headers.put(Metadata.Key.of("authorization", Metadata.ASCII_STRING_MARSHALLER), "Bearer " + token);
        return LedgerServiceGrpc.newBlockingStub(channel)
                .withInterceptors(MetadataUtils.newAttachHeadersInterceptor(headers));
    }

    private BigDecimal postgresBalanceOf(Account account) {
        return accountRepository.findById(account.getId()).orElseThrow().getBalance();
    }

    private Account createAccount(String balance) {
        return createAccount(UUID.randomUUID(), CurrencyType.USD, AccountStatus.ACTIVE, balance);
    }

    private Account createAccount(UUID userId, CurrencyType currency, AccountStatus status, String balance) {
        Account account = new Account();
        account.setUserId(userId);
        account.setStatus(status);
        account.setName("USER");
        account.setType(AccountType.ASSET);
        account.setCurrency(currency);
        account.setBalance(new BigDecimal(balance));
        return accountRepository.save(account);
    }

    private static TransactionRequest transfer(Account from, Account to, String amount) {
        TransactionRequest request = new TransactionRequest();
        request.setReferenceId(UUID.randomUUID());
        request.setType(TransactionType.TRANSFER);
        request.setDebitAccountId(from.getId());
        request.setCreditAccountId(to.getId());
        request.setSenderId(from.getUserId());
        request.setReceiverId(to.getUserId());
        request.setAmount(new BigDecimal(amount));
        request.setCurrency(CurrencyType.USD);
        return request;
    }

    private static String token(UUID userId, String audience) throws Exception {
        Instant now = Instant.now();
        SignedJWT jwt = new SignedJWT(
                new JWSHeader.Builder(JWSAlgorithm.PS256).type(new JOSEObjectType("at+jwt"))
                        .keyID(SIGNING_KEY.getKeyID()).build(),
                new JWTClaimsSet.Builder().issuer(ISSUER).audience(audience).subject(userId.toString())
                        .jwtID(UUID.randomUUID().toString()).issueTime(Date.from(now))
                        .expirationTime(Date.from(now.plusSeconds(60))).build());
        jwt.sign(new RSASSASigner(SIGNING_KEY));
        return jwt.serialize();
    }

    private static RSAKey signingKey() {
        try {
            return new RSAKeyGenerator(2048).keyID("test-key").generate();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static HttpServer jwksServer() {
        try {
            HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
            byte[] body = new JWKSet(SIGNING_KEY.toPublicJWK()).toString().getBytes(StandardCharsets.UTF_8);
            server.createContext("/oauth2/jwks", exchange -> {
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
                exchange.close();
            });
            server.start();
            return server;
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
