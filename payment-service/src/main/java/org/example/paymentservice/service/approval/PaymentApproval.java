package org.example.paymentservice.service.approval;

import org.example.paymentservice.dto.PaymentRequest;

import java.math.BigDecimal;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

/**
 * Compares a payment with what the user approved, as authorization-service wrote it into the token.
 *
 * <p>An approval names the payment's idempotency key. That makes it work only once, without having to remember which
 * ones were used: {@code payments} is unique on user and key, so sending it again returns the same payment.
 */
public final class PaymentApproval {

    private PaymentApproval() {
    }

    /** @param authorizationDetails from a verified token */
    public static boolean covers(List<Map<String, Object>> authorizationDetails, PaymentRequest payment) {
        return authorizationDetails.stream().anyMatch(approved -> covers(approved, payment));
    }

    private static boolean covers(Map<String, Object> approved, PaymentRequest payment) {
        String receiver = payment.receiverId() == null ? null : payment.receiverId().toString();

        return payment.type().name().toLowerCase(Locale.ROOT).equals(approved.get("type"))
                && payment.idempotencyKey().equals(approved.get("idempotencyKey"))
                && Objects.equals(receiver, approved.get("receiverId"))
                && payment.currency().equals(approved.get("currency"))
                && approved.get("amount") instanceof String amount
                && new BigDecimal(amount).compareTo(payment.amount()) == 0;
    }
}
