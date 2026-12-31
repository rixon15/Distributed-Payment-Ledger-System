package org.example.paymentservice.core.config;

import org.springframework.boot.grpc.server.autoconfigure.GrpcServerExecutorProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

@Configuration
public class GrpcServerConfig {

    @Bean(destroyMethod = "shutdown")
    public ExecutorService grpcServerExecutor() {
        return Executors.newThreadPerTaskExecutor(Thread.ofVirtual().name("grpc-", 0).factory());
    }

    /**
     * Virtual threads, because a call may spend seconds waiting for the ledger. gRPC's default would keep a platform
     * thread for each of them, and {@code spring.threads.virtual.enabled} doesn't reach it.
     */
    @Bean
    public GrpcServerExecutorProvider grpcServerExecutorProvider(ExecutorService grpcServerExecutor) {
        return () -> grpcServerExecutor;
    }
}
