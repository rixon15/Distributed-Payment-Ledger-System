package org.example.gatewayservice.openapi;

import io.swagger.v3.oas.models.security.SecurityRequirement;
import org.example.gatewayservice.core.openapi.ApiDescription;
import org.example.gatewayservice.ledger.BalanceListResponse;
import org.example.gatewayservice.ledger.BalanceResponse;
import org.example.gatewayservice.payment.PaymentResponse;
import org.example.gatewayservice.payment.SubmittedPaymentResponse;
import org.example.gatewayservice.support.OpenApiSpec;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.springdoc.core.customizers.OpenApiCustomizer;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Bean;
import org.springframework.test.web.servlet.MockMvc;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Keeps the committed {@code openapi.yaml} equal to what the controllers say, so every change to the public API is
 * visible in a diff. After an intended change, run this test with {@code -Dopenapi.update=true}.
 */
@SpringBootTest(properties = {
        "GATEWAY_REDIS_PASSWORD=test",
        "springdoc.api-docs.enabled=true",
        "springdoc.api-docs.version=openapi_3_1",
        "springdoc.writer-with-order-by-keys=true",
        "springdoc.default-produces-media-type=application/json",
        "gateway.routes.api-docs=/v3/api-docs,/v3/api-docs.yaml"
})
@AutoConfigureMockMvc(addFilters = false)
class OpenApiSpecTest {

    private static final List<Class<? extends Record>> RESPONSES = List.of(
            BalanceResponse.class, BalanceListResponse.class, PaymentResponse.class, SubmittedPaymentResponse.class);

    @Autowired
    private MockMvc mockMvc;

    @Test
    void committedSpecMatchesTheCode() throws Exception {
        String generated = mockMvc.perform(get("/v3/api-docs.yaml")).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);

        if (Boolean.getBoolean("openapi.update")) Files.writeString(OpenApiSpec.FILE, generated);

        assertThat(generated)
                .as("The public API changed. If that is intended, run this test with -Dopenapi.update=true and commit openapi.yaml")
                .isEqualTo(Files.readString(OpenApiSpec.FILE));
    }

    @TestConfiguration
    static class Completions {

        /** springdoc ignores the annotation that says both are needed. Listed separately, either would do. */
        @Bean
        OpenApiCustomizer tokenAndProof() {
            return api -> api.addSecurityItem(
                    new SecurityRequirement().addList(ApiDescription.TOKEN).addList(ApiDescription.PROOF));
        }

        /** springdoc doesn't know jspecify's {@code @Nullable}, and would call every response field optional. */
        @Bean
        OpenApiCustomizer requiredResponseFields() {
            return api -> RESPONSES.forEach(response -> Arrays.stream(response.getRecordComponents())
                    .filter(field -> !field.getAnnotatedType().isAnnotationPresent(Nullable.class))
                    .forEach(field -> api.getComponents().getSchemas().get(response.getSimpleName())
                            .addRequiredItem(field.getName())));
        }
    }
}
