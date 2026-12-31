package org.example.paymentservice.service.recovery;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;
import java.util.Objects;

/**
 * @param firstDelay  how long a payment may stay unfinished before recovery takes it up. Doubles after every attempt.
 * @param maxDelay    the longest wait between two attempts
 * @param giveUpAfter how long recovery tries at least before a person has to look at the payment
 * @param minAttempts how often recovery tries at least before that. Without it, a payment that was only waiting for
 *                    this service to come back would be given up after a single attempt.
 * @param alertAfter  how long a payment may stay unfinished before someone is told
 * @param batchSize   how many payments are recovered at the same time, and so how many calls the bank gets at once
 */
@ConfigurationProperties(prefix = "app.recovery")
public record RecoveryProperties(
        Duration firstDelay,
        Duration maxDelay,
        Duration giveUpAfter,
        int minAttempts,
        Duration alertAfter,
        int batchSize
) {

    public RecoveryProperties {
        Objects.requireNonNull(firstDelay, "app.recovery.first-delay must be set");
        Objects.requireNonNull(maxDelay, "app.recovery.max-delay must be set");
        Objects.requireNonNull(giveUpAfter, "app.recovery.give-up-after must be set");
        Objects.requireNonNull(alertAfter, "app.recovery.alert-after must be set");
        if (!firstDelay.isPositive() || maxDelay.compareTo(firstDelay) < 0) {
            throw new IllegalArgumentException("app.recovery.first-delay must be above zero and at most max-delay");
        }
        if (minAttempts <= 0 || batchSize <= 0) {
            throw new IllegalArgumentException("app.recovery.min-attempts and batch-size must be set and above zero");
        }
    }

    /** The wait after the given attempt, counted from 1. */
    Duration delayAfter(int attempt) {
        Duration delay = firstDelay;
        for (int i = 1; i < attempt && delay.compareTo(maxDelay) < 0; i++) {
            delay = delay.multipliedBy(2);
        }
        return delay.compareTo(maxDelay) < 0 ? delay : maxDelay;
    }
}
