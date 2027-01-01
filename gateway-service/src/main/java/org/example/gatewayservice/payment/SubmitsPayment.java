package org.example.gatewayservice.payment;

import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.enums.ParameterIn;
import io.swagger.v3.oas.annotations.headers.Header;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import org.example.gatewayservice.core.openapi.Problem;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/** Describes the answers all payment submissions share, for {@code openapi.yaml}. */
@Target(ElementType.METHOD)
@Retention(RetentionPolicy.RUNTIME)
@ApiResponse(responseCode = "201", description = "The payment has ended: `COMPLETED`, or `FAILED` with a `failureReason`",
        headers = @Header(name = "Location", description = "The payment", schema = @Schema(type = "string")))
@ApiResponse(responseCode = "202", description = "Still `PENDING`; poll the `Location`",
        headers = @Header(name = "Location", description = "The payment", schema = @Schema(type = "string")))
@ApiResponse(responseCode = "403", description = "`approval_required`: nothing was saved. Let the user approve the "
        + "payment at authorization-service (`authorization_details`), then repeat the request with the same "
        + "`Idempotency-Key` and the new access token", content = @Content(
        mediaType = "application/problem+json", schema = @Schema(implementation = Problem.class)))
@ApiResponse(responseCode = "413", description = "The body is larger than any valid payment", content = @Content(
        mediaType = "application/problem+json", schema = @Schema(implementation = Problem.class)))
@ApiResponse(responseCode = "415", description = "The body is not `application/json`", content = @Content(
        mediaType = "application/problem+json", schema = @Schema(implementation = Problem.class)))
@ApiResponse(responseCode = "422", description = "`idempotency_key_reused`: the key belongs to a different request",
        content = @Content(mediaType = "application/problem+json", schema = @Schema(implementation = Problem.class)))
@ApiResponse(responseCode = "429", description = "`payment_limit_reached`: nothing was saved, the key may be used again later",
        content = @Content(mediaType = "application/problem+json", schema = @Schema(implementation = Problem.class)))
@Parameter(name = SignedRequestFactory.CONTENT_DIGEST, in = ParameterIn.HEADER, required = true,
        schema = @Schema(type = "string"), description = "Hash of the exact body: `sha-256=:<base64>:`")
@Parameter(name = SignedRequestFactory.SIGNATURE_INPUT, in = ParameterIn.HEADER, required = true,
        schema = @Schema(type = "string"), description = "RFC 9421. Must cover exactly these four parts: "
        + "`sig1=(\"@method\" \"@target-uri\" \"content-digest\" \"idempotency-key\");created=<unix seconds>;"
        + "tag=\"payment-request\"`. Accepted for 60 seconds; a repeated request is signed again.")
@Parameter(name = SignedRequestFactory.SIGNATURE, in = ParameterIn.HEADER, required = true,
        schema = @Schema(type = "string"), description = "RFC 9421: `sig1=:<base64>:`, made with the DPoP key "
        + "(ES256 for P-256 keys, PS256 for RSA keys)")
@interface SubmitsPayment {

    String OUTCOME_UNKNOWN = """
            A 500, 503 or 504 with the code `payment_outcome_unknown` means the payment may exist. Repeat the request \
            with the same `Idempotency-Key`: it returns the payment or creates it. A new key could pay twice.""";
}
