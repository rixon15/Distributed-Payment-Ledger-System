package org.example.gatewayservice.grpc;

import org.example.grpc.auth.AuthServiceGrpc;
import org.example.grpc.ledger.LedgerServiceGrpc;
import org.example.grpc.payment.PaymentServiceGrpc;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.grpc.client.GrpcChannelFactory;

/**
 * Service names double as channel names and as the audience of the tokens sent over that channel.
 */
@Configuration
public class GrpcClientConfig {

    private static final String AUTH_SERVICE = "auth-service";
    private static final String LEDGER_SERVICE = "ledger-service";
    private static final String PAYMENT_SERVICE = "payment-service";

    @Bean
    AuthServiceGrpc.AuthServiceBlockingStub authServiceBlockingStub(GrpcChannelFactory channels) {
        return AuthServiceGrpc.newBlockingStub(channels.createChannel(AUTH_SERVICE));
    }

    @Bean
    LedgerServiceGrpc.LedgerServiceBlockingStub ledgerServiceBlockingStub(GrpcChannelFactory channels) {
        return LedgerServiceGrpc.newBlockingStub(channels.createChannel(LEDGER_SERVICE))
                .withInterceptors(new ResolvedTokenClientInterceptor(LEDGER_SERVICE));
    }

    @Bean
    PaymentServiceGrpc.PaymentServiceBlockingStub paymentServiceBlockingStub(GrpcChannelFactory channels) {
        return PaymentServiceGrpc.newBlockingStub(channels.createChannel(PAYMENT_SERVICE))
                .withInterceptors(new ResolvedTokenClientInterceptor(PAYMENT_SERVICE));
    }

}
