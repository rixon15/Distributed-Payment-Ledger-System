package org.example.paymentservice.chaos.redis;

import org.example.paymentservice.support.SignedRequests;
import com.github.tomakehurst.wiremock.client.WireMock;
import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import eu.rekawek.toxiproxy.Proxy;
import eu.rekawek.toxiproxy.ToxiproxyClient;
import org.awaitility.Awaitility;
import org.example.paymentservice.dto.PaymentRequest;
import org.example.paymentservice.model.Payment;
import org.example.paymentservice.model.PaymentStatus;
import org.example.paymentservice.model.PaymentType;
import org.example.paymentservice.service.PaymentResultWaiter;
import org.example.paymentservice.service.PaymentService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.util.ReflectionTestUtils;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.Network;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.containers.ToxiproxyContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.kafka.KafkaContainer;
import org.testcontainers.utility.DockerImageName;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.assertj.core.api.Assertions.assertThat;

/** Redis is down while the application starts, comes up, breaks and comes back. */
@SpringBootTest(properties = "app.redis.subscribe-retry-interval=500ms")
@Testcontainers
@ActiveProfiles("test")
@SuppressWarnings("resource")
class RedisChaosTest {

    private static final int REDIS_PROXY_PORT = 26379;
    private static final Network NETWORK = Network.newNetwork();

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine");

    @Container
    static final KafkaContainer KAFKA = new KafkaContainer(DockerImageName.parse("apache/kafka:3.7.0"));

    @Container
    static final GenericContainer<?> REDIS = new GenericContainer<>(DockerImageName.parse("redis:7-alpine"))
            .withExposedPorts(6379).withNetwork(NETWORK).withNetworkAliases("redis");

    @Container
    static final ToxiproxyContainer TOXIPROXY =
            new ToxiproxyContainer(DockerImageName.parse("ghcr.io/shopify/toxiproxy:2.11.0"))
                    .withNetwork(NETWORK).withExposedPorts(8474, REDIS_PROXY_PORT);

    @RegisterExtension
    static WireMockExtension wireMock = WireMockExtension.newInstance()
            .options(wireMockConfig().dynamicPort())
            .build();

    private static Proxy redisProxy;

    @Autowired
    private PaymentService paymentService;
    @Autowired
    private PaymentResultWaiter waiter;
    @Autowired
    private RedisMessageListenerContainer subscription;
    @Autowired
    private KafkaTemplate<String, String> kafkaTemplate;

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) throws Exception {
        redisProxy = new ToxiproxyClient(TOXIPROXY.getHost(), TOXIPROXY.getControlPort())
                .createProxy("redis", "0.0.0.0:" + REDIS_PROXY_PORT, "redis:6379");
        redisProxy.disable();

        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add("spring.kafka.bootstrap-servers", KAFKA::getBootstrapServers);
        registry.add("spring.data.redis.host", TOXIPROXY::getHost);
        registry.add("spring.data.redis.port", () -> TOXIPROXY.getMappedPort(REDIS_PROXY_PORT));
        registry.add("spring.grpc.server.port", () -> "0");
        // The test profile's 500ms can cut off the first call of a cold JVM
        registry.add("app.rest-client.read-timeout-ms", () -> "3000");
        registry.add("app.risk-engine.url", () -> "http://localhost:" + wireMock.getPort() + "/mock-risk-engine");
    }

    @Test
    void resultsArriveWithoutRedis_andPromptlyOnceItIsBack() throws Exception {
        wireMock.stubFor(WireMock.post("/mock-risk-engine/evaluate").willReturn(okJson("""
                {"status": "APPROVED", "reason": "OK"}
                """)));

        // Down since before the application started: the result is found when the wait is over
        assertThat(subscription.isListening()).isFalse();
        assertThat(timeToResult(Duration.ofSeconds(4))).isGreaterThanOrEqualTo(Duration.ofSeconds(4));

        redisProxy.enable();
        Awaitility.await().atMost(Duration.ofSeconds(20)).until(subscription::isListening);
        assertPromptAgain();

        redisProxy.disable();
        assertThat(timeToResult(Duration.ofSeconds(4))).isGreaterThanOrEqualTo(Duration.ofSeconds(4));

        redisProxy.enable();
        assertPromptAgain();
    }

    /** The connection comes back a moment after Redis does, and there is no signal for it, so try until it has. */
    private void assertPromptAgain() {
        Awaitility.await().atMost(Duration.ofSeconds(40)).untilAsserted(() ->
                assertThat(timeToResult(Duration.ofSeconds(5))).isLessThan(Duration.ofSeconds(3)));
    }

    /** Pays, waits for the result, lets the ledger answer meanwhile, and returns how long the wait took. */
    private Duration timeToResult(Duration maxWait) throws Exception {
        Payment payment = paymentService.processPayment(UUID.randomUUID(), new PaymentRequest(
                UUID.randomUUID(), "key-1", PaymentType.TRANSFER, new BigDecimal("10"), "USD"), SignedRequests.any(), true);

        try (ExecutorService callers = Executors.newSingleThreadExecutor()) {
            long start = System.nanoTime();
            Future<Payment> result = callers.submit(() -> waiter.await(payment, maxWait));
            Awaitility.await().pollInterval(Duration.ofMillis(10)).until(() ->
                    ((Map<?, ?>) ReflectionTestUtils.getField(waiter, "waiting")).containsKey(payment.getId()));

            kafkaTemplate.send("transaction.response", payment.getId().toString(), """
                    {"referenceId": "%s", "type": "TRANSFER", "status": "POSTED", "reasonCode": "SUCCESS"}
                    """.formatted(payment.getId())).get();

            assertThat(result.get().getStatus()).isEqualTo(PaymentStatus.COMPLETED);
            return Duration.ofNanos(System.nanoTime() - start);
        }
    }
}
