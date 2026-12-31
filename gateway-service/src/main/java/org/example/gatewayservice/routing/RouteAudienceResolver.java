package org.example.gatewayservice.routing;

import org.example.gatewayservice.core.config.GatewayProperties;
import org.springframework.stereotype.Component;

import java.util.Comparator;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;

/**
 * Decides which internal service a request is for, and so which audience its token must be exchanged for.
 *
 * <p>Prefixes match whole path segments ({@code /balance} covers {@code /balance/x} but not {@code /balances}) and
 * the longest one wins. The path is compared exactly as the client sent it: an encoded or non-normalised spelling
 * finds no route and is refused instead of being guessed at.
 */
@Component
public class RouteAudienceResolver {

    private final Map<String, String> audienceByPrefix = new HashMap<>();

    public RouteAudienceResolver(GatewayProperties properties) {
        properties.routes().forEach((audience, prefixes) -> prefixes.forEach(prefix -> register(prefix, audience)));
    }

    public Optional<String> audienceFor(String path) {
        return audienceByPrefix.entrySet().stream()
                .filter(route -> covers(route.getKey(), path))
                .max(Comparator.comparingInt(route -> route.getKey().length()))
                .map(Map.Entry::getValue);
    }

    private void register(String prefix, String audience) {
        // "/" would silently give every forgotten route an audience, which is what the startup check must catch
        if (!prefix.startsWith("/") || prefix.endsWith("/"))
            throw new IllegalArgumentException(
                    "gateway.routes prefix must start with '/' and not end with one: '" + prefix + "'");

        String existing = audienceByPrefix.putIfAbsent(prefix, audience);

        if (existing != null)
            throw new IllegalArgumentException(
                    "gateway.routes maps '" + prefix + "' to both " + existing + " and " + audience);
    }

    private static boolean covers(String prefix, String path) {
        return path.equals(prefix) || path.startsWith(prefix + "/");
    }

}
