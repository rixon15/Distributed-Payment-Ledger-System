package org.example.gatewayservice;

import org.junit.jupiter.api.Test;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestComponent;
import org.springframework.context.annotation.Import;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

@SpringBootTest(properties = "GATEWAY_REDIS_PASSWORD=test")
class GatewayServiceApplicationTests {

    @Test
    void contextLoads() {
    }

    @Test
    void refusesToStart_whenControllerPathHasNoAudience() {
        assertThatThrownBy(() -> start(WithForgottenController.class, "--GATEWAY_REDIS_PASSWORD=test"))
                .hasStackTraceContaining("without an audience in gateway.routes: [/forgotten]");
    }

    @Test
    void refusesToStart_whenRedisPasswordIsBlank() {
        assertThatThrownBy(() -> start(GatewayServiceApplication.class, "--GATEWAY_REDIS_PASSWORD="))
                .hasStackTraceContaining("spring.data.redis.password must not be empty");
    }

    /** Points at a variable that never exists, so the result does not depend on the developer's own environment. */
    @Test
    void refusesToStart_whenRedisPasswordVariableIsUnset() {
        assertThatThrownBy(() -> start(GatewayServiceApplication.class,
                "--spring.data.redis.password=${GATEWAY_TEST_UNSET_VARIABLE}"))
                .hasStackTraceContaining("Could not resolve placeholder 'GATEWAY_TEST_UNSET_VARIABLE'");
    }

    private static void start(Class<?> source, String redisPassword) {
        new SpringApplicationBuilder(source).run("--server.port=0", redisPassword).close();
    }

    @Import({GatewayServiceApplication.class, ForgottenController.class})
    static class WithForgottenController {
    }

    // @TestComponent keeps component scanning from pulling this into the other tests
    @RestController
    @TestComponent
    static class ForgottenController {

        @GetMapping("/forgotten")
        String forgotten() {
            return "";
        }
    }
}
