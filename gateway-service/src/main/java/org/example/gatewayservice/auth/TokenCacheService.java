package org.example.gatewayservice.auth;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.stereotype.Service;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

import java.time.Duration;
import java.time.Instant;
import java.util.Optional;

/**
 * Caches internal tokens per (opaque token, audience). Without the audience in the key, a token minted for one
 * service would be replayed to another, which rejects its {@code aud} and turns a valid client token into a 401.
 *
 * <p>The opaque token is a live credential, so only its hash is written to Redis.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class TokenCacheService {

    private static final String KEY_PREFIX = "phantom-token:";

    private final RedisTemplate<String, String> redisTemplate;
    private final ObjectMapper objectMapper;

    public Optional<CachedToken> get(String opaqueToken, String audience) {
        String json = redisTemplate.opsForValue().get(key(opaqueToken, audience));
        if (json == null) return Optional.empty();

        try {
            return Optional.ofNullable(objectMapper.readValue(json, CachedToken.class));
        } catch (JacksonException e) {
            // The entry holds a token, and parser messages can quote their input
            log.warn("Ignoring unreadable token cache entry for {}: {}", audience, e.getClass().getSimpleName());
            return Optional.empty();
        }
    }

    public void put(String opaqueToken, String audience, CachedToken token) {
        Duration ttl = Duration.between(Instant.now(), token.expiresAt());
        if (ttl.isNegative() || ttl.isZero()) return;

        redisTemplate.opsForValue().set(key(opaqueToken, audience), objectMapper.writeValueAsString(token), ttl);
    }

    private static String key(String opaqueToken, String audience) {
        return KEY_PREFIX + audience + ":" + AccessTokenHash.of(opaqueToken);
    }
}
