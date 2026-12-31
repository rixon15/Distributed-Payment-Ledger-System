package org.example.gatewayservice.grpc;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import org.hibernate.validator.constraints.time.DurationMin;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

import java.time.Duration;

/**
 * The same limits apply to every internal service, but each service has a breaker of its own.
 *
 * @param window               how many of the latest calls are judged. Nothing is judged before that many were made.
 * @param failureRatePercent   share of failed calls in the window that opens the breaker
 * @param openDuration         how long calls are refused before the service is tried again
 * @param trialCalls           calls let through after that; their failure rate decides between closing and reopening
 */
@Validated
@ConfigurationProperties(prefix = "gateway.circuit-breaker")
public record CircuitBreakerProperties(
        @Min(1) int window,
        @Min(1) @Max(100) int failureRatePercent,
        @NotNull @DurationMin(seconds = 1) Duration openDuration,
        @Min(1) int trialCalls
) {
}
