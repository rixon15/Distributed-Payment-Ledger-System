package org.example.gatewayservice.routing;

import org.example.gatewayservice.core.config.GatewayProperties;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class RouteAudienceResolverTest {

    private final RouteAudienceResolver resolver = resolver(Map.of(
            "ledger-service", List.of("/balance", "/transfers/statement"),
            "payment-service", List.of("/transfers")));

    @Test
    void matchesPrefixAndEverythingBelowIt() {
        assertThat(resolver.audienceFor("/balance")).contains("ledger-service");
        assertThat(resolver.audienceFor("/balance/")).contains("ledger-service");
        assertThat(resolver.audienceFor("/transfers/42/status")).contains("payment-service");
    }

    @Test
    void longestPrefixWins() {
        assertThat(resolver.audienceFor("/transfers/statement/2026")).contains("ledger-service");
    }

    @ParameterizedTest
    @ValueSource(strings = {"/", "/balances", "/Balance", "//balance", "/%62alance", "/wp-admin", "/x/balance"})
    void refusesAnythingElse(String path) {
        assertThat(resolver.audienceFor(path)).isEmpty();
    }

    @Test
    void rejectsPrefixClaimedByTwoServices() {
        Map<String, List<String>> routes = Map.of("ledger-service", List.of("/a"), "payment-service", List.of("/a"));

        assertThatThrownBy(() -> resolver(routes)).hasMessageContaining("'/a'");
    }

    @ParameterizedTest
    @ValueSource(strings = {"/", "balance", "/balance/"})
    void rejectsMalformedPrefix(String prefix) {
        Map<String, List<String>> routes = Map.of("ledger-service", List.of(prefix));

        assertThatThrownBy(() -> resolver(routes)).isInstanceOf(IllegalArgumentException.class);
    }

    private static RouteAudienceResolver resolver(Map<String, List<String>> routes) {
        return new RouteAudienceResolver(new GatewayProperties("https://api.example.test", routes));
    }
}
