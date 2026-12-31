package org.example.paymentservice.core.config;

import org.apache.kafka.clients.admin.NewTopic;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.config.TopicBuilder;
import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.util.backoff.ExponentialBackOff;

@Configuration
public class KafkaConfig {

    /**
     * Retries a failed record until it works, instead of skipping it after Spring Kafka's default of 10 attempts.
     * Listeners must discard records that can never succeed, since one of those would block its partition.
     */
    @Bean
    public DefaultErrorHandler kafkaErrorHandler(
            @Value("${app.kafka.retry-max-interval-ms:30000}") long maxIntervalMs
    ) {
        ExponentialBackOff backOff = new ExponentialBackOff(200, 2);
        backOff.setMaxInterval(maxIntervalMs);
        return new DefaultErrorHandler(backOff);
    }

    @Bean
    public NewTopic transactionRequestTopic() {
        return TopicBuilder.name("transaction.request")
                .partitions(3)
                .replicas(1)
                .build();
    }

    @Bean
    public NewTopic transactionResponsesTopic() {
        return TopicBuilder.name("transaction.response")
                .partitions(3)
                .replicas(1)
                .build();
    }
}
