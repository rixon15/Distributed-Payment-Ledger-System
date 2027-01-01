package org.example.paymentservice.service.approval;

import org.example.paymentservice.dto.PaymentRequest;
import org.example.paymentservice.model.PaymentType;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.math.BigDecimal;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

class PaymentApprovalTest {

    private static final String RECEIVER = "22222222-2222-2222-2222-222222222222";
    private static final Map<String, Object> APPROVED = Map.of("type", "transfer", "idempotencyKey", "key-1",
            "receiverId", RECEIVER, "amount", "500.00", "currency", "EUR");

    @Test
    void coversThePaymentItNames() {
        assertThat(PaymentApproval.covers(List.of(APPROVED), transfer())).isTrue();
        assertThat(PaymentApproval.covers(List.of(), transfer())).isFalse();
    }

    @ParameterizedTest
    @CsvSource({"type, withdrawal", "idempotencyKey, key-2", "receiverId, 33333333-3333-3333-3333-333333333333",
            "amount, 499.99", "currency, USD"})
    void coversNoOtherPayment(String field, String approvedValue) {
        Map<String, Object> other = new HashMap<>(APPROVED);
        other.put(field, approvedValue);
        assertThat(PaymentApproval.covers(List.of(other), transfer())).isFalse();

        other.remove(field);
        assertThat(PaymentApproval.covers(List.of(other), transfer())).isFalse();
    }

    @Test
    void withdrawalHasNoReceiver() {
        Map<String, Object> approved = new HashMap<>(APPROVED);
        approved.put("type", "withdrawal");
        PaymentRequest withdrawal =
                new PaymentRequest(null, "key-1", PaymentType.WITHDRAWAL, new BigDecimal("500"), "EUR");

        assertThat(PaymentApproval.covers(List.of(approved), withdrawal)).isFalse();
        approved.remove("receiverId");
        assertThat(PaymentApproval.covers(List.of(approved), withdrawal)).isTrue();
    }

    private static PaymentRequest transfer() {
        return new PaymentRequest(UUID.fromString(RECEIVER), "key-1", PaymentType.TRANSFER, new BigDecimal("500"), "EUR");
    }
}
