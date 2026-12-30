package org.example.gatewayservice.grpc;

import io.grpc.CallOptions;
import io.grpc.Channel;
import org.example.gatewayservice.auth.InternalToken;
import org.example.gatewayservice.auth.ResolvedTokenContext;
import org.example.grpc.ledger.LedgerServiceGrpc;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

/** The accepting path is covered by LedgerControllerIntegrationTest. */
class ResolvedTokenClientInterceptorTest {

    private final Channel channel = mock(Channel.class);
    private final ResolvedTokenClientInterceptor interceptor = new ResolvedTokenClientInterceptor("ledger-service");

    @AfterEach
    void tearDown() {
        ResolvedTokenContext.clear();
    }

    @Test
    void refusesTokenMintedForAnotherService() {
        ResolvedTokenContext.set(new InternalToken("payment-service", "secret-jwt"));

        assertThatThrownBy(this::call)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("payment-service")
                .hasMessageNotContaining("secret-jwt");
        verifyNoInteractions(channel);
    }

    @Test
    void refusesCallWithoutToken() {
        assertThatThrownBy(this::call).isInstanceOf(IllegalStateException.class);
        verifyNoInteractions(channel);
    }

    private void call() {
        interceptor.interceptCall(LedgerServiceGrpc.getGetBalanceMethod(), CallOptions.DEFAULT, channel);
    }
}
