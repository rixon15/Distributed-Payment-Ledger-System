package org.example.paymentservice.signature;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;
import java.util.Objects;

/**
 * @param publicBaseUrl the gateway's public address, which clients sign as part of the URL. Must equal the gateway's
 *                      {@code gateway.public-base-url}, or every payment is refused.
 * @param maxAge        how old a signature may be. Also how far the client's clock may be ahead of ours.
 */
@ConfigurationProperties(prefix = "app.signed-requests")
public record SignedRequestProperties(String publicBaseUrl, Duration maxAge) {

    public SignedRequestProperties {
        if (publicBaseUrl == null || publicBaseUrl.isBlank()) {
            throw new IllegalArgumentException("app.signed-requests.public-base-url must be set");
        }
        Objects.requireNonNull(maxAge, "app.signed-requests.max-age must be set");

        if (publicBaseUrl.endsWith("/")) {
            publicBaseUrl = publicBaseUrl.substring(0, publicBaseUrl.length() - 1);
        }
    }
}
