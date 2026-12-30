package org.example.gatewayservice.grpc;

import io.grpc.*;
import org.example.gatewayservice.auth.InternalToken;
import org.example.gatewayservice.auth.ResolvedTokenContext;

/**
 * Attaches the caller's internal token to calls to one service, and refuses to send that service a token minted for
 * another. A mismatch means {@code gateway.routes} and the controller disagree: a gateway bug, which must not reach
 * the client as the 401 the downstream service would answer with.
 */
public class ResolvedTokenClientInterceptor implements ClientInterceptor {

    private static final Metadata.Key<String> AUTHORIZATION_KEY =
            Metadata.Key.of("authorization", Metadata.ASCII_STRING_MARSHALLER);

    private final String audience;

    public ResolvedTokenClientInterceptor(String audience) {
        this.audience = audience;
    }

    @Override
    public <ReqT, RespT> ClientCall<ReqT, RespT> interceptCall(MethodDescriptor<ReqT, RespT> methodDescriptor,
                                                               CallOptions callOptions, Channel channel) {
        InternalToken token = ResolvedTokenContext.get();

        if (token == null)
            throw new IllegalStateException("No caller token for a call to " + audience);
        if (!audience.equals(token.audience()))
            throw new IllegalStateException(
                    "Refusing to send a token for " + token.audience() + " to " + audience + ", check gateway.routes");

        return new ForwardingClientCall.SimpleForwardingClientCall<>(channel.newCall(methodDescriptor, callOptions)) {
            @Override
            public void start(Listener<RespT> responseListener, Metadata headers) {
                headers.put(AUTHORIZATION_KEY, "Bearer " + token.accessToken());
                super.start(responseListener, headers);
            }
        };
    }

}
