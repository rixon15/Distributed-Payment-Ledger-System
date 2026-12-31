package org.example.gatewayservice.auth;

/**
 * An internal JWT together with the only service that accepts it.
 */
public record InternalToken(String audience, String accessToken) {
}
