package org.example.gatewayservice.core.openapi;

import io.swagger.v3.oas.annotations.media.Schema;

import java.util.List;

/**
 * Describes the error body in {@code openapi.yaml}. The real one is Spring's {@code ProblemDetail}, whose extra
 * fields {@code code} and {@code errors} are untyped and so invisible to the generator.
 */
@Schema(name = "Problem", description = "RFC 9457 problem details")
public record Problem(
        String title,
        int status,
        String detail,
        String instance,
        @Schema(description = "Only for errors a client is expected to handle in code",
                allowableValues = {"approval_required", "idempotency_key_reused", "payment_limit_reached",
                        "payment_outcome_unknown"})
        String code,
        @Schema(description = "Every wrong field of the body, only for a 400") List<Field> errors
) {

    @Schema(name = "FieldProblem")
    public record Field(String field, String message) {
    }
}
