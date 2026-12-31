package org.example.gatewayservice.core.openapi;

import io.swagger.v3.oas.annotations.headers.Header;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/** Errors every endpoint can answer with. */
@Target(ElementType.TYPE)
@Retention(RetentionPolicy.RUNTIME)
@ApiResponse(responseCode = "400", description = "Invalid request", content = @Content(
        mediaType = "application/problem+json", schema = @Schema(implementation = Problem.class)))
@ApiResponse(responseCode = "401", description = "The access token or the DPoP proof was refused", content = @Content(
        mediaType = "application/problem+json", schema = @Schema(implementation = Problem.class)),
        headers = @Header(name = "WWW-Authenticate", description = "Names which of the two was refused",
                schema = @Schema(type = "string")))
@ApiResponse(responseCode = "500", description = "Unexpected failure", content = @Content(
        mediaType = "application/problem+json", schema = @Schema(implementation = Problem.class)))
@ApiResponse(responseCode = "502", description = "An internal service gave an unexpected answer", content = @Content(
        mediaType = "application/problem+json", schema = @Schema(implementation = Problem.class)))
@ApiResponse(responseCode = "503", description = "Temporarily unavailable", content = @Content(
        mediaType = "application/problem+json", schema = @Schema(implementation = Problem.class)),
        headers = @Header(name = "Retry-After", description = "Seconds to wait, not always present",
                schema = @Schema(type = "integer")))
@ApiResponse(responseCode = "504", description = "An internal service took too long", content = @Content(
        mediaType = "application/problem+json", schema = @Schema(implementation = Problem.class)))
public @interface CommonErrors {
}
