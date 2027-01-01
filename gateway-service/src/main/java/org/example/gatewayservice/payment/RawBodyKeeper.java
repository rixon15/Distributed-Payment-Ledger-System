package org.example.gatewayservice.payment;

import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import org.springframework.core.MethodParameter;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpInputMessage;
import org.springframework.http.converter.HttpMessageConverter;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.servlet.mvc.method.annotation.RequestBodyAdviceAdapter;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Type;

/**
 * Keeps the bytes of a payment's body before they are parsed. The client signed exactly these, and writing the parsed
 * request out again would give different ones.
 */
@RestControllerAdvice(assignableTypes = PaymentController.class)
@RequiredArgsConstructor
class RawBodyKeeper extends RequestBodyAdviceAdapter {

    private static final String ATTRIBUTE = RawBodyKeeper.class.getName();

    /** Spring's proxy, which always leads to the current request. */
    private final HttpServletRequest request;

    static byte[] bodyOf(HttpServletRequest request) {
        if (request.getAttribute(ATTRIBUTE) instanceof byte[] body) return body;
        throw new IllegalStateException("The body of this request was not kept");
    }

    @Override
    public boolean supports(MethodParameter parameter, Type targetType,
                            Class<? extends HttpMessageConverter<?>> converterType) {
        return true;
    }

    @Override
    public HttpInputMessage beforeBodyRead(HttpInputMessage message, MethodParameter parameter, Type targetType,
                                           Class<? extends HttpMessageConverter<?>> converterType) throws IOException {
        // Small, because BodySizeLimitFilter counts what is read
        byte[] body = message.getBody().readAllBytes();
        request.setAttribute(ATTRIBUTE, body);

        return new HttpInputMessage() {
            @Override
            public InputStream getBody() {
                return new ByteArrayInputStream(body);
            }

            @Override
            public HttpHeaders getHeaders() {
                return message.getHeaders();
            }
        };
    }
}
