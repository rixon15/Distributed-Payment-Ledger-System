package org.example.paymentservice.signature;

import org.example.paymentservice.core.exception.InvalidPaymentException;
import org.example.paymentservice.dto.PaymentRequest;
import org.example.paymentservice.model.CurrencyType;
import org.example.paymentservice.model.PaymentType;
import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.cfg.CoercionAction;
import tools.jackson.databind.cfg.CoercionInputShape;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.type.LogicalType;

import java.math.BigDecimal;
import java.util.Arrays;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * Reads the payment out of the bytes the user signed. Only call it with a request {@link SignatureVerifier} accepted.
 *
 * <p>Knows the public API's paths and JSON, so a change to either must be made here and in the gateway. Forgetting one
 * refuses payments; it can't make an unsigned value count.
 */
@Component
public class SignedPaymentReader {

    /** What fits DECIMAL(19, 4). Refuses exponents, signs and extra decimals instead of rounding money. */
    private static final Pattern AMOUNT = Pattern.compile("\\d{1,15}(\\.\\d{1,4})?");
    private static final Pattern UUID_FORMAT =
            Pattern.compile("[0-9a-fA-F]{8}(-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}");

    /** As strict as the gateway's: refuses unknown fields, repeated fields, and numbers where text is expected. */
    private static final JsonMapper JSON = JsonMapper.builder()
            .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .withCoercionConfig(LogicalType.Textual, coercion -> coercion
                    .setCoercion(CoercionInputShape.Integer, CoercionAction.Fail)
                    .setCoercion(CoercionInputShape.Float, CoercionAction.Fail)
                    .setCoercion(CoercionInputShape.Boolean, CoercionAction.Fail))
            .build();

    private final Map<String, PaymentType> typesByUri;

    public SignedPaymentReader(SignedRequestProperties properties) {
        String base = properties.publicBaseUrl();
        this.typesByUri = Map.of(
                base + "/v1/transfers", PaymentType.TRANSFER,
                base + "/v1/deposits", PaymentType.DEPOSIT,
                base + "/v1/withdrawals", PaymentType.WITHDRAWAL);
    }

    /** @throws InvalidPaymentException if this isn't a valid payment; the message may be shown to the client */
    public PaymentRequest read(SignedRequest request) {
        PaymentType type = typesByUri.get(request.targetUri());

        if (type == null) {
            throw new InvalidPaymentException("The signed URL is not one of this API's payment URLs");
        }

        if (type == PaymentType.TRANSFER) {
            TransferBody body = parse(request.body(), TransferBody.class);
            return payment(request, type, receiver(body.receiverId()), body.amount(), body.currency());
        }

        CashBody body = parse(request.body(), CashBody.class);
        return payment(request, type, null, body.amount(), body.currency());
    }

    private static PaymentRequest payment(SignedRequest request, PaymentType type, UUID receiverId, String amount,
                                          String currency) {
        return new PaymentRequest(receiverId, request.idempotencyKey(), type, amount(amount), currency(currency));
    }

    private static <T> T parse(byte[] body, Class<T> type) {
        try {
            T parsed = JSON.readValue(body, type);
            if (parsed != null) return parsed;
        } catch (JacksonException _) {
            // Its message quotes the body
        }
        throw new InvalidPaymentException("The signed body is not a valid request");
    }

    private static UUID receiver(String value) {
        // UUID.fromString alone also accepts shortened forms such as "1-1-1-1-1"
        if (value == null || !UUID_FORMAT.matcher(value).matches()) {
            throw new InvalidPaymentException("receiverId must be a UUID");
        }
        return UUID.fromString(value);
    }

    private static BigDecimal amount(String value) {
        if (value == null || !AMOUNT.matcher(value).matches() || new BigDecimal(value).signum() == 0) {
            throw new InvalidPaymentException("amount must be a decimal above zero with at most 4 decimals");
        }
        return new BigDecimal(value);
    }

    private static String currency(String value) {
        if (Arrays.stream(CurrencyType.values()).noneMatch(currency -> currency.name().equals(value))) {
            throw new InvalidPaymentException("currency must be a supported currency");
        }
        return value;
    }

    private record TransferBody(String receiverId, String amount, String currency) {
    }

    private record CashBody(String amount, String currency) {
    }
}
