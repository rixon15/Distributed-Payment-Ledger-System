package org.example.gatewayservice.core.config;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

import java.util.List;
import java.util.Map;

/**
 * @param publicBaseUrl externally visible {@code scheme://host[:port]} of the gateway. Used to rebuild the exact
 *                      DPoP {@code htu} the client signed, independent of any client-supplied forwarding headers.
 * @param routes        internal service name to the path prefixes it serves. The service name is the audience the
 *                      caller's token is exchanged for, so it must match authorization-service's
 *                      {@code internal-token.audiences}.
 */
@Validated
@ConfigurationProperties(prefix = "gateway")
public record GatewayProperties(
        @NotBlank String publicBaseUrl,
        @NotEmpty Map<@NotBlank String, @NotEmpty List<@NotBlank String>> routes
) {

    public GatewayProperties {
        if (publicBaseUrl != null && publicBaseUrl.endsWith("/")) {
            publicBaseUrl = publicBaseUrl.substring(0, publicBaseUrl.length() - 1);
        }
    }

}
