package org.example.gatewayservice.auth;

import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

import java.time.Duration;

import static org.mockito.Mockito.*;

class DpopReplayGuardTest {

    /** A proof dated 60s ahead is accepted from now until 60s after its iat, 120s in total. */
    @Test
    @SuppressWarnings("unchecked")
    void remembersJtiForAsLongAsItsProofCouldBeAccepted() {
        RedisTemplate<String, String> redisTemplate = mock(RedisTemplate.class);
        ValueOperations<String, String> values = mock(ValueOperations.class);
        when(redisTemplate.opsForValue()).thenReturn(values);
        when(values.setIfAbsent(any(), any(), any(Duration.class))).thenReturn(true);

        new DpopReplayGuard(redisTemplate).checkAndRecord("jti-1");

        verify(values).setIfAbsent("dpop-jti:jti-1", "1", Duration.ofSeconds(120));
    }
}
