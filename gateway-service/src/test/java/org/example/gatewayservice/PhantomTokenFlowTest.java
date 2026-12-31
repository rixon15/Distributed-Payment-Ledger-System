package org.example.gatewayservice;

import com.google.protobuf.Timestamp;
import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.jwk.Curve;
import com.nimbusds.jose.jwk.ECKey;
import com.nimbusds.jose.jwk.gen.ECKeyGenerator;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.grpc.ManagedChannel;
import io.grpc.Server;
import io.grpc.Status;
import io.grpc.inprocess.InProcessChannelBuilder;
import io.grpc.inprocess.InProcessServerBuilder;
import io.grpc.stub.StreamObserver;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.example.gatewayservice.auth.DpopProofValidator;
import org.example.gatewayservice.auth.DpopReplayGuard;
import org.example.gatewayservice.auth.PhantomTokenResolver;
import org.example.gatewayservice.auth.ResolvedTokenContext;
import org.example.gatewayservice.auth.TokenCacheService;
import org.example.gatewayservice.core.config.GatewayProperties;
import org.example.gatewayservice.grpc.CircuitBreakerClientInterceptor;
import org.example.gatewayservice.routing.RouteAudienceResolver;
import org.example.gatewayservice.support.DpopProofs;
import org.example.grpc.auth.AuthServiceGrpc;
import org.example.grpc.auth.ResolvedToken;
import org.example.grpc.auth.TokenExchangeRequest;
import org.example.grpc.auth.TokenExchangeResponse;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.json.JsonMapper;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/**
 * Drives requests through the real filter, resolver, cache and proof validation. Only the two network neighbours are
 * faked: authorization-service in process, and Redis as a map (expiry is not simulated).
 */
class PhantomTokenFlowTest {

    private static final String BASE_URL = "https://api.example.test";

    private final List<TokenExchangeRequest> exchanges = new CopyOnWriteArrayList<>();
    private final AtomicReference<Status> authFailure = new AtomicReference<>();
    private final Map<String, String> redisEntries = new ConcurrentHashMap<>();
    private final SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();
    private final CircuitBreaker authBreaker = CircuitBreaker.ofDefaults("auth-service");

    private RedisTemplate<String, String> redisTemplate;
    private Server authServer;
    private ManagedChannel authChannel;
    private ECKey clientKey;
    private MockMvc mockMvc;

    @BeforeEach
    void setUp() throws Exception {
        clientKey = new ECKeyGenerator(Curve.P_256).generate();
        redisTemplate = mapBackedRedis();

        String serverName = InProcessServerBuilder.generateName();
        authServer = InProcessServerBuilder.forName(serverName).directExecutor()
                .addService(new FakeAuthService()).build().start();
        authChannel = InProcessChannelBuilder.forName(serverName).directExecutor().build();

        JsonMapper jsonMapper = JsonMapper.builder().build();
        GatewayProperties properties = new GatewayProperties(BASE_URL, Map.of(
                "ledger-service", List.of("/v1/balance"), "payment-service", List.of("/v1/transfers")));

        PhantomTokenResolver resolver = new PhantomTokenResolver(
                new TokenCacheService(redisTemplate, jsonMapper), new DpopProofValidator(),
                new DpopReplayGuard(redisTemplate), AuthServiceGrpc.newBlockingStub(authChannel)
                        .withInterceptors(new CircuitBreakerClientInterceptor(authBreaker, Duration.ofSeconds(10))));

        mockMvc = MockMvcBuilders.standaloneSetup(new EchoTokenController())
                .addFilters(new PhantomTokenFilter(
                        new RouteAudienceResolver(properties), resolver, properties, jsonMapper, meterRegistry))
                .build();
    }

    @AfterEach
    void tearDown() throws InterruptedException {
        authChannel.shutdownNow().awaitTermination(5, TimeUnit.SECONDS);
        authServer.shutdownNow().awaitTermination(5, TimeUnit.SECONDS);
    }

    @Test
    void sameOpaqueToken_getsSeparateInternalTokenPerService() throws Exception {
        request("/v1/balance").andExpect(status().isOk()).andExpect(content().string("jwt-for-ledger-service"));
        request("/v1/transfers").andExpect(status().isOk()).andExpect(content().string("jwt-for-payment-service"));
        request("/v1/balance").andExpect(content().string("jwt-for-ledger-service"));

        assertThat(exchanges).extracting(TokenExchangeRequest::getResource)
                .containsExactly("ledger-service", "payment-service");
    }

    @Test
    void authServiceOutage_isInvisibleToCachedTokens_and503ForOthers() throws Exception {
        request("/v1/balance").andExpect(status().isOk());
        authFailure.set(Status.UNAVAILABLE);

        request("/v1/balance").andExpect(status().isOk());
        request("/v1/transfers")
                .andExpect(status().isServiceUnavailable())
                .andExpect(header().doesNotExist("WWW-Authenticate"));
    }

    @Test
    void openAuthBreaker_isInvisibleToCachedTokens_andTellsOthersWhenToRetry() throws Exception {
        request("/v1/balance").andExpect(status().isOk());
        authBreaker.transitionToOpenState();

        request("/v1/balance").andExpect(status().isOk());
        request("/v1/transfers")
                .andExpect(status().isServiceUnavailable())
                .andExpect(header().string("Retry-After", "10"));
        assertThat(exchanges).hasSize(1);
    }

    @Test
    void writesNeverUseACachedToken_soARevokedOneIsRefusedAtOnce() throws Exception {
        request("/v1/transfers").andExpect(status().isOk()); // cached by a read

        post("/v1/transfers").andExpect(status().isOk());
        post("/v1/transfers").andExpect(status().isOk());
        assertThat(exchanges).hasSize(3);

        authFailure.set(Status.UNAVAILABLE);
        request("/v1/transfers").andExpect(status().isOk());
        post("/v1/transfers").andExpect(status().isServiceUnavailable());
    }

    @Test
    void resourceRejectedByAuthService_isGatewaysFault_notClients() throws Exception {
        authFailure.set(Status.INVALID_ARGUMENT);

        request("/v1/balance").andExpect(status().isBadGateway());
    }

    @Test
    void replayedProof_isRejected() throws Exception {
        String proof = proofFor("/v1/balance");

        request("/v1/balance", "DPoP opaque-token", proof).andExpect(status().isOk());
        request("/v1/balance", "DPoP opaque-token", proof)
                .andExpect(status().isUnauthorized())
                .andExpect(header().string("WWW-Authenticate",
                        "DPoP error=\"invalid_dpop_proof\", algs=\"ES256 PS256\""));
    }

    @Test
    void redisOutage_failsClosed_withoutLoadingAuthService() throws Exception {
        when(redisTemplate.opsForValue()).thenThrow(new RedisConnectionFailureException("down"));

        request("/v1/balance").andExpect(status().isServiceUnavailable());

        assertThat(exchanges).isEmpty();
    }

    @Test
    void unknownPath_is404_withoutTouchingRedisOrAuthService() throws Exception {
        mockMvc.perform(get("/wp-admin")).andExpect(status().isNotFound());

        assertThat(meterRegistry.counter("gateway.requests.unmapped").count()).isEqualTo(1);
        assertThat(redisEntries).isEmpty();
        assertThat(exchanges).isEmpty();
    }

    @Test
    void bearerScheme_isRejected_andDpopSchemeIsCaseInsensitive() throws Exception {
        request("/v1/balance", "Bearer opaque-token", proofFor("/v1/balance"))
                .andExpect(status().isUnauthorized())
                .andExpect(header().string("WWW-Authenticate", "DPoP algs=\"ES256 PS256\""));
        request("/v1/balance", "dpop opaque-token", proofFor("/v1/balance")).andExpect(status().isOk());
    }

    @Test
    void responsesAreNotCacheable_andRedisNeverSeesTheOpaqueToken() throws Exception {
        request("/v1/balance").andExpect(header().string("Cache-Control", "no-store"));

        assertThat(redisEntries.keySet()).isNotEmpty().noneMatch(key -> key.contains("opaque-token"));
    }

    private ResultActions request(String path) throws Exception {
        return request(path, "DPoP opaque-token", proofFor(path));
    }

    private ResultActions request(String path, String authorization, String proof) throws Exception {
        return mockMvc.perform(get(path).header("Authorization", authorization).header("DPoP", proof));
    }

    private ResultActions post(String path) throws Exception {
        return mockMvc.perform(MockMvcRequestBuilders.post(path)
                .header("Authorization", "DPoP opaque-token").header("DPoP", proofFor("POST", path)));
    }

    private String proofFor(String path) throws Exception {
        return proofFor("GET", path);
    }

    private String proofFor(String method, String path) throws Exception {
        return DpopProofs.proof(clientKey, JWSAlgorithm.ES256, method, BASE_URL + path, Instant.now(), "opaque-token");
    }

    @SuppressWarnings("unchecked")
    private RedisTemplate<String, String> mapBackedRedis() {
        ValueOperations<String, String> values = mock(ValueOperations.class);
        when(values.get(any())).thenAnswer(call -> redisEntries.get(call.<String>getArgument(0)));
        when(values.setIfAbsent(anyString(), anyString(), any(Duration.class))).thenAnswer(call ->
                redisEntries.putIfAbsent(call.getArgument(0), call.getArgument(1)) == null);
        doAnswer(call -> redisEntries.put(call.getArgument(0), call.getArgument(1)))
                .when(values).set(anyString(), anyString(), any(Duration.class));

        RedisTemplate<String, String> template = mock(RedisTemplate.class);
        when(template.opsForValue()).thenReturn(values);
        return template;
    }

    private class FakeAuthService extends AuthServiceGrpc.AuthServiceImplBase {

        @Override
        public void exchangeToken(TokenExchangeRequest request, StreamObserver<TokenExchangeResponse> observer) {
            if (authFailure.get() != null) {
                observer.onError(authFailure.get().asRuntimeException());
                return;
            }

            exchanges.add(request);

            try {
                observer.onNext(TokenExchangeResponse.newBuilder().setResolved(ResolvedToken.newBuilder()
                        .setAccessToken("jwt-for-" + request.getResource())
                        .setCnfJkt(clientKey.computeThumbprint().toString())
                        .setExpiresAt(Timestamp.newBuilder()
                                .setSeconds(Instant.now().plusSeconds(60).getEpochSecond()))).build());
                observer.onCompleted();
            } catch (JOSEException e) {
                observer.onError(e);
            }
        }
    }

    @RestController
    static class EchoTokenController {

        @RequestMapping({"/v1/balance", "/v1/transfers"})
        String token() {
            return ResolvedTokenContext.get().accessToken();
        }
    }
}
