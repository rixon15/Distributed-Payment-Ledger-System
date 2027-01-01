package org.example.authorizationservice.approval;

import org.jspecify.annotations.Nullable;
import org.springframework.security.oauth2.core.endpoint.OAuth2AuthorizationRequest;
import org.springframework.security.oauth2.server.authorization.OAuth2Authorization;
import tools.jackson.core.JacksonException;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.cfg.CoercionAction;
import tools.jackson.databind.cfg.CoercionInputShape;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.type.LogicalType;

import java.math.BigDecimal;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * One payment a client asks the user to approve, sent as {@code authorization_details} (RFC 9396). The page shows
 * these values and the token carries the same ones, so what the user saw is what payment-service accepts.
 *
 * @param idempotencyKey of the payment this is for. Makes the approval work once: payment-service saves only one
 *                       payment per user and key.
 * @param receiverId     only for transfers
 */
public record PaymentApproval(
        String type,
        String idempotencyKey,
        @Nullable UUID receiverId,
        BigDecimal amount,
        String currency
) {

    public static final String PARAMETER = "authorization_details";
    public static final String TRANSFER = "transfer";
    public static final String WITHDRAWAL = "withdrawal";
    public static final Set<String> TYPES = Set.of(TRANSFER, WITHDRAWAL);

    /** The formats payment-service accepts, so that nobody approves a payment that can't be made. */
    private static final Pattern IDEMPOTENCY_KEY = Pattern.compile("[\\x21-\\x7E]{1,255}");
    private static final Pattern AMOUNT = Pattern.compile("\\d{1,15}(\\.\\d{1,4})?");
    private static final Pattern CURRENCY = Pattern.compile("[A-Z]{3}");
    private static final Pattern UUID_FORMAT =
            Pattern.compile("[0-9a-fA-F]{8}(-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}");

    /** Refuses whatever could be read in two ways, such as repeated fields, and whatever the page wouldn't show. */
    private static final JsonMapper JSON = JsonMapper.builder()
            .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .withCoercionConfig(LogicalType.Textual, coercion -> coercion
                    .setCoercion(CoercionInputShape.Integer, CoercionAction.Fail)
                    .setCoercion(CoercionInputShape.Float, CoercionAction.Fail)
                    .setCoercion(CoercionInputShape.Boolean, CoercionAction.Fail))
            .build();

    /** @return the payment an authorization is about, empty for an ordinary login */
    public static Optional<PaymentApproval> of(OAuth2Authorization authorization) {
        OAuth2AuthorizationRequest request = authorization.getAttribute(OAuth2AuthorizationRequest.class.getName());

        return request == null ? Optional.empty() : of(request.getAdditionalParameters());
    }

    /**
     * @param parameters of an authorization request
     * @throws IllegalArgumentException if they ask for anything but exactly one valid payment
     */
    public static Optional<PaymentApproval> of(Map<String, Object> parameters) {
        Object value = parameters.get(PARAMETER);

        if (value == null) return Optional.empty();
        // Sent more than once, it arrives as an array
        if (!(value instanceof String json)) throw new IllegalArgumentException("must be sent once");

        return Optional.of(parse(json));
    }

    private static PaymentApproval parse(String json) {
        Detail[] details;

        try {
            details = JSON.readValue(json, Detail[].class);
        } catch (JacksonException _) {
            // Its message quotes the input
            throw new IllegalArgumentException("must be a JSON array of one payment, without unknown fields");
        }
        if (details == null || details.length != 1 || details[0] == null) {
            throw new IllegalArgumentException("must contain exactly one payment");
        }
        return details[0].validated();
    }

    /** For the token and the token response. */
    public Map<String, Object> toDetail() {
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("type", type);
        detail.put("idempotencyKey", idempotencyKey);
        if (receiverId != null) detail.put("receiverId", receiverId.toString());
        detail.put("amount", amount.toPlainString());
        detail.put("currency", currency);
        return detail;
    }

    private record Detail(String type, String idempotencyKey, String receiverId, String amount, String currency) {

        PaymentApproval validated() {
            require(type != null && TYPES.contains(type), "type must be one of " + TYPES);
            require(matches(IDEMPOTENCY_KEY, idempotencyKey), "idempotencyKey must be 1 to 255 visible ASCII characters");
            require(matches(AMOUNT, amount) && new BigDecimal(amount).signum() > 0,
                    "amount must be a decimal above zero with at most 4 decimals");
            require(matches(CURRENCY, currency), "currency must be a currency code");
            require(TRANSFER.equals(type) ? matches(UUID_FORMAT, receiverId) : receiverId == null,
                    "receiverId must be a UUID for a transfer, and absent otherwise");

            return new PaymentApproval(type, idempotencyKey, receiverId == null ? null : UUID.fromString(receiverId),
                    new BigDecimal(amount), currency);
        }

        private static boolean matches(Pattern pattern, String value) {
            return value != null && pattern.matcher(value).matches();
        }

        private static void require(boolean valid, String message) {
            if (!valid) throw new IllegalArgumentException(message);
        }
    }
}
