package org.example.gatewayservice.core.config;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.serializer.StringRedisSerializer;
import org.springframework.util.Assert;

@Configuration
public class RedisConfig {

    /**
     * Binding {@code spring.data.redis.password} leaves an unset variable as the literal text
     * "${GATEWAY_REDIS_PASSWORD}" and uses that as the password. {@code @Value} resolves strictly, so injecting it
     * here stops startup and names the missing variable.
     */
    RedisConfig(@Value("${spring.data.redis.password}") String password) {
        Assert.hasText(password, "spring.data.redis.password must not be empty");
    }

    @Bean
    public RedisTemplate<String, String> redisTemplate(RedisConnectionFactory connectionFactory) {
        RedisTemplate<String, String> template = new RedisTemplate<>();
        template.setConnectionFactory(connectionFactory);

        template.setKeySerializer(new StringRedisSerializer());
        template.setValueSerializer(new StringRedisSerializer());
        template.setHashKeySerializer(new StringRedisSerializer());
        template.setHashValueSerializer(new StringRedisSerializer());

        template.afterPropertiesSet();
        return template;
    }

}
