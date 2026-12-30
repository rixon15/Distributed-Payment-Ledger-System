package org.example.gatewayservice.auth;

import lombok.RequiredArgsConstructor;
import org.example.gatewayservice.auth.exception.DpopValidationException;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.stereotype.Service;

import java.time.Duration;

@Service
@RequiredArgsConstructor
public class DpopReplayGuard {

    private static final String KEY_PREFIX = "dpop-jti:";

    /**
     * A proof is accepted from FRESHNESS_WINDOW before its iat until FRESHNESS_WINDOW after it, so one dated in the
     * future stays valid for twice the window. Forgetting its jti any sooner would allow a replay.
     */
    static final Duration RETENTION = DpopProofValidator.FRESHNESS_WINDOW.multipliedBy(2);

    private final RedisTemplate<String, String> redisTemplate;

    public void checkAndRecord(String jti) {
        Boolean firstUse = redisTemplate.opsForValue()
                .setIfAbsent(KEY_PREFIX + jti, "1", RETENTION);

        if(firstUse == null || !firstUse)
            throw new DpopValidationException("DPoP proof jti has already been used");
    }

}
