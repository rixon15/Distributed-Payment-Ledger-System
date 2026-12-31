package org.example.paymentservice.signature;

import org.example.paymentservice.core.exception.InvalidPaymentException;
import org.example.paymentservice.dto.PaymentRequest;
import org.example.paymentservice.model.PaymentType;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class SignedPaymentReaderTest {

    private static final String BASE = "https://api.example.com";
    private static final String RECEIVER = "22222222-2222-2222-2222-222222222222";

    private final SignedPaymentReader reader =
            new SignedPaymentReader(new SignedRequestProperties(BASE, Duration.ofSeconds(60)));

    private PaymentRequest read(String url, String body) {
        return reader.read(new SignedRequest(url, "key-1", body.getBytes(StandardCharsets.UTF_8), "", "", ""));
    }

    @Test
    void theUrlDecidesTheType() {
        String cash = "{\"amount\": \"10.5\", \"currency\": \"EUR\"}";

        assertThat(read(BASE + "/v1/deposits", cash)).isEqualTo(
                new PaymentRequest(null, "key-1", PaymentType.DEPOSIT, new BigDecimal("10.5"), "EUR"));
        assertThat(read(BASE + "/v1/withdrawals", cash).type()).isEqualTo(PaymentType.WITHDRAWAL);
        assertThat(read(BASE + "/v1/transfers",
                "{ \"currency\":\"USD\",\n\"receiverId\":\"" + RECEIVER + "\", \"amount\":\"1\" }")).isEqualTo(
                new PaymentRequest(UUID.fromString(RECEIVER), "key-1", PaymentType.TRANSFER, new BigDecimal("1"), "USD"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"/v1/deposits?x=1", "/v1/deposits/", "/v1/payments", "/v2/deposits", ""})
    void otherUrlsAreRefused(String path) {
        assertInvalid(BASE + path, "{\"amount\": \"10\", \"currency\": \"USD\"}");
        assertInvalid("https://test.example.com/v1/deposits", "{\"amount\": \"10\", \"currency\": \"USD\"}");
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "0", "0.0000", "-10", "+10", "1e3", "10.00001", "10.", ".5", "1,000", "NaN", " 10",
            "1234567890123456"})
    void unusableAmountIsRefused(String amount) {
        assertInvalid(BASE + "/v1/deposits", "{\"amount\": \"" + amount + "\", \"currency\": \"USD\"}");
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "", "null", "[]", "{}", "{\"amount\": \"10\"}", "{\"currency\": \"USD\"}",
            "{\"amount\": 10, \"currency\": \"USD\"}",
            "{\"amount\": \"10\", \"currency\": \"XYZ\"}",
            "{\"amount\": \"10\", \"currency\": \"USD\", \"note\": \"hi\"}",
            "{\"amount\": \"10\", \"amount\": \"9999\", \"currency\": \"USD\"}",
            "{\"amount\": \"10\", \"currency\": \"USD\"} {}",
            "{\"amount\": \"10\", \"currency\": \"USD\", \"receiverId\": \"" + RECEIVER + "\"}"
    })
    void ambiguousOrInvalidBodyIsRefused(String body) {
        assertInvalid(BASE + "/v1/deposits", body);
    }

    @ParameterizedTest
    @ValueSource(strings = {"\"\"", "\"1-1-1-1-1\"", "\"bob\"", "null"})
    void unusableReceiverIsRefused(String receiver) {
        assertInvalid(BASE + "/v1/transfers",
                "{\"receiverId\": " + receiver + ", \"amount\": \"10\", \"currency\": \"USD\"}");
    }

    private void assertInvalid(String url, String body) {
        assertThatThrownBy(() -> read(url, body)).isInstanceOf(InvalidPaymentException.class);
    }
}
