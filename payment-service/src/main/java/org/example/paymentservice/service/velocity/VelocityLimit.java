package org.example.paymentservice.service.velocity;

import lombok.Getter;
import lombok.RequiredArgsConstructor;

/** The message is shown to the user. It names the limit but not its size. */
@Getter
@RequiredArgsConstructor
public enum VelocityLimit {
    PAYMENT_COUNT("Too many payments in a short time. Try again later."),
    TOTAL_AMOUNT("This payment would exceed your limit for the total amount of recent payments."),
    NEW_RECEIVER("This payment would exceed the limit for a receiver you have only recently started paying.");

    private final String message;
}
