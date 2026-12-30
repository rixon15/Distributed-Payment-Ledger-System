package com.openfashion.ledgerservice.core.config;

import io.lettuce.core.ClientOptions;
import io.lettuce.core.SocketOptions;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.connection.lettuce.LettuceClientConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.serializer.StringRedisSerializer;

import java.time.Duration;

@Configuration
public class RedisConfig {

    /** Below the gateway's 2s deadline, so a Redis outage is reported as one and not as a timeout. */
    private static final Duration READ_TIMEOUT = Duration.ofSeconds(1);

    @Bean
    public RedisTemplate<String, String> balanceTemplate(RedisConnectionFactory connectionFactory) {
        return stringTemplate(connectionFactory);
    }

    /**
     * Connection for balance queries, separate from the write path's: that one runs blocking stream reads and may
     * wait out a reconnect for up to a minute, while a query should fail at once.
     *
     * <p>Not a default candidate, so everything else keeps getting Spring Boot's own connection factory.
     */
    @Bean(defaultCandidate = false)
    LettuceConnectionFactory balanceReadConnectionFactory(LettuceConnectionFactory connectionFactory) {
        LettuceClientConfiguration clientConfiguration = LettuceClientConfiguration.builder()
                .commandTimeout(READ_TIMEOUT)
                .clientOptions(ClientOptions.builder()
                        .disconnectedBehavior(ClientOptions.DisconnectedBehavior.REJECT_COMMANDS)
                        .socketOptions(SocketOptions.builder().connectTimeout(READ_TIMEOUT).build())
                        .build())
                .build();

        return new LettuceConnectionFactory(connectionFactory.getStandaloneConfiguration(), clientConfiguration);
    }

    @Bean(defaultCandidate = false)
    RedisTemplate<String, String> balanceReadTemplate(
            @Qualifier("balanceReadConnectionFactory") LettuceConnectionFactory connectionFactory) {
        return stringTemplate(connectionFactory);
    }

    private static RedisTemplate<String, String> stringTemplate(RedisConnectionFactory connectionFactory) {
        RedisTemplate<String, String> template = new RedisTemplate<>();
        template.setConnectionFactory(connectionFactory);
        // Using String serializers for both because HINCRBYFLOAT
        // expects raw string representations of numbers
        template.setKeySerializer(new StringRedisSerializer());
        template.setValueSerializer(new StringRedisSerializer());
        template.setHashKeySerializer(new StringRedisSerializer());
        template.setHashValueSerializer(new StringRedisSerializer());
        return template;
    }
}
