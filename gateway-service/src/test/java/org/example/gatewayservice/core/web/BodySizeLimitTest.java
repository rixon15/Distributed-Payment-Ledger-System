package org.example.gatewayservice.core.web;

import org.example.gatewayservice.auth.InternalToken;
import org.example.gatewayservice.auth.PhantomTokenResolver;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import java.io.ByteArrayInputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpRequest.BodyPublisher;
import java.net.http.HttpRequest.BodyPublishers;
import java.net.http.HttpResponse;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/** Over a real connection, because MockMvc has no chunked bodies. A body within the limit is refused as invalid. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = "GATEWAY_REDIS_PASSWORD=test")
class BodySizeLimitTest {

    private static final int LIMIT = 1024;

    @MockitoBean
    private PhantomTokenResolver phantomTokenResolver;
    @Value("${local.server.port}")
    private int port;

    @BeforeEach
    void setUp() {
        when(phantomTokenResolver.resolve(any())).thenReturn(new InternalToken("payment-service", "internal-jwt"));
    }

    @Test
    void largestAllowedBodyIsRead() throws Exception {
        assertThat(post(BodyPublishers.ofByteArray(body(LIMIT))).statusCode()).isEqualTo(400);
        assertThat(post(chunked(LIMIT)).statusCode()).isEqualTo(400);
    }

    @Test
    void declaredSizeAboveTheLimit_isRefusedBeforeAuthentication() throws Exception {
        assertTooLarge(post(BodyPublishers.ofByteArray(body(LIMIT + 1))));
        verifyNoInteractions(phantomTokenResolver);
    }

    @Test
    void chunkedBodyIsCounted() throws Exception {
        assertTooLarge(post(chunked(LIMIT + 1)));
        assertTooLarge(post(chunked(50_000)));
    }

    private static void assertTooLarge(HttpResponse<String> response) {
        assertThat(response.statusCode()).isEqualTo(413);
        assertThat(response.headers().firstValue("Content-Type")).hasValue("application/problem+json");
        assertThat(response.body()).contains("must not be larger than 1024 bytes");
    }

    private HttpResponse<String> post(BodyPublisher body) throws Exception {
        try (HttpClient client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build()) {
            return client.send(HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/v1/deposits"))
                    .header("Authorization", "DPoP opaque-token").header("DPoP", "proof")
                    .header("Idempotency-Key", "key-1").header("Content-Type", "application/json")
                    .POST(body).build(), HttpResponse.BodyHandlers.ofString());
        }
    }

    /** A publisher that doesn't know its length makes the client send chunks without a Content-Length. */
    private static BodyPublisher chunked(int size) {
        return BodyPublishers.ofInputStream(() -> new ByteArrayInputStream(body(size)));
    }

    /** Valid JSON of exactly this size, but not a valid deposit. */
    private static byte[] body(int size) {
        return ("{" + " ".repeat(size - 2) + "}").getBytes();
    }
}
