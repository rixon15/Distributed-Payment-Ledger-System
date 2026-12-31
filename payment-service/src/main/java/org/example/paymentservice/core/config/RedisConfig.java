package org.example.paymentservice.core.config;

import org.example.paymentservice.service.PaymentResultWaiter;
import org.example.paymentservice.service.PaymentSettledPublisher;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.listener.ChannelTopic;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;

@Configuration
public class RedisConfig {

    /**
     * One subscription per instance, shared by all waiting callers. Started by {@link RedisSubscriptionStarter},
     * because a container that starts with the application stops it from starting when Redis is down.
     */
    @Bean
    public RedisMessageListenerContainer paymentSettledListenerContainer(
            RedisConnectionFactory connectionFactory, PaymentResultWaiter waiter
    ) {
        RedisMessageListenerContainer container = new RedisMessageListenerContainer();
        container.setConnectionFactory(connectionFactory);
        container.addMessageListener(waiter, new ChannelTopic(PaymentSettledPublisher.CHANNEL));
        container.setAutoStartup(false);
        return container;
    }
}
