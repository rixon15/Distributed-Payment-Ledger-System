package org.example.grpcauth;

import org.example.grpcauth.exception.InsufficientScopeException;

import org.jspecify.annotations.Nullable;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Verified identity of the caller, built from a JWT that passed every check in the verifier.
 *
 * @param subject   the {@code sub} claim; for internal tokens this is the user's id
 * @param audience  the {@code aud} claim
 * @param scopes    granted scopes, from the {@code scope} claim
 * @param tokenId   the {@code jti} claim
 * @param issuedAt  the {@code iat} claim
 * @param expiresAt the {@code exp} claim
 * @param keyThumbprint the {@code cnf.jkt} claim: RFC 7638 thumbprint of the client's own key, {@code null} if the
 *                      token isn't bound to one. Not checked here, for services that verify signatures of the client.
 * @param authorizationDetails the {@code authorization_details} claim (RFC 9396): what exactly the user agreed to, such
 *                      as one payment. Empty if there is none. Its content is up to the service that understands it.
 */
public record AuthenticatedPrincipal(
        String subject,
        Set<String> audience,
        Set<String> scopes,
        String tokenId,
        Instant issuedAt,
        Instant expiresAt,
        @Nullable String keyThumbprint,
        List<Map<String, Object>> authorizationDetails
) {

    public AuthenticatedPrincipal {
        Objects.requireNonNull(subject, "subject");
        Objects.requireNonNull(audience, "audience");
        Objects.requireNonNull(scopes, "scopes");
        Objects.requireNonNull(tokenId, "tokenId");
        Objects.requireNonNull(issuedAt, "issuedAt");
        Objects.requireNonNull(expiresAt, "expiresAt");
        Objects.requireNonNull(authorizationDetails, "authorizationDetails");
        audience = Set.copyOf(audience);
        scopes = Set.copyOf(scopes);
        authorizationDetails = List.copyOf(authorizationDetails);
    }

    public boolean hasScope(String scope) {
        return scopes.contains(scope);
    }

    /**
     * @throws InsufficientScopeException if the scope was not granted; translated to {@code PERMISSION_DENIED}
     */
    public void requireScope(String scope) {
        if(!hasScope(scope)) throw new InsufficientScopeException(scope);
    }

}
