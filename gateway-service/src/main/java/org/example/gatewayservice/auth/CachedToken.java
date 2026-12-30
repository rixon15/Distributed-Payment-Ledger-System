package org.example.gatewayservice.auth;

import java.time.Instant;
import java.util.Objects;

public record CachedToken(
        String accessToken,
        String cnfJkt,
        Instant expiresAt
) {

    /** Rejects incomplete cache entries while they are deserialized, so they count as a miss. */
    public CachedToken {
        Objects.requireNonNull(accessToken, "accessToken");
        Objects.requireNonNull(cnfJkt, "cnfJkt");
        Objects.requireNonNull(expiresAt, "expiresAt");
    }
}
