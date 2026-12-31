package org.example.gatewayservice.core.config;

import org.springframework.boot.jackson.autoconfigure.JsonMapperBuilderCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.cfg.CoercionAction;
import tools.jackson.databind.cfg.CoercionInputShape;
import tools.jackson.databind.type.LogicalType;

@Configuration
public class StrictJsonConfig {

    /**
     * Refuses JSON that could be read in more than one way, instead of guessing what the client meant:
     * <ul>
     *   <li>unknown fields, usually a typo or a field the client believes has an effect;</li>
     *   <li>the same field twice, where another reader of the request could pick the other one;</li>
     *   <li>numbers where text is expected. Many JSON libraries read numbers as floating point, which can't hold
     *   every amount exactly, so amounts must be strings.</li>
     * </ul>
     */
    @Bean
    JsonMapperBuilderCustomizer strictJson() {
        return builder -> builder
                .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
                .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
                .withCoercionConfig(LogicalType.Textual, coercion -> coercion
                        .setCoercion(CoercionInputShape.Integer, CoercionAction.Fail)
                        .setCoercion(CoercionInputShape.Float, CoercionAction.Fail)
                        .setCoercion(CoercionInputShape.Boolean, CoercionAction.Fail));
    }
}
