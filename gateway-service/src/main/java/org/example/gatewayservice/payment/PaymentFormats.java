package org.example.gatewayservice.payment;

/**
 * What a payment request may contain. Checked here so that a client learns about all wrong fields at once, by the
 * names it used. payment-service checks again and has the last word.
 */
final class PaymentFormats {

    // Java checks the whole value anyway. In openapi.yaml a pattern without ^ and $ would mean "contains".

    static final String UUID = "^[0-9a-fA-F]{8}(-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}$";

    /** The lookahead demands a digit other than 0, so the amount is above zero. */
    static final String AMOUNT = "^(?=.*[1-9])\\d{1,15}(\\.\\d{1,4})?$";
    static final String AMOUNT_MESSAGE = "must be a decimal string above zero with at most 4 decimals, such as \"10.50\"";

    static final String CURRENCY = "^(USD|EUR|RON)$";
    static final String CURRENCY_MESSAGE = "must be one of USD, EUR, RON";

    private PaymentFormats() {
    }
}
