package org.example.paymentservice.support;

import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.util.TestSocketUtils;

/**
 * Where tests put their WireMock stand-in for the bank and the risk engine. A free port instead of the 8081 of the
 * built-in simulators, so the tests also run while payment-service itself is running.
 */
public final class ExternalServices {

    public static final int PORT = TestSocketUtils.findAvailableTcpPort();

    private ExternalServices() {
    }

    public static void register(DynamicPropertyRegistry registry) {
        registry.add("app.bank.url", () -> "http://localhost:" + PORT + "/mock-bank");
        registry.add("app.risk-engine.url", () -> "http://localhost:" + PORT + "/mock-risk-engine");
    }
}
