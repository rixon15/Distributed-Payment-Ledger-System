package org.example.gatewayservice.payment;

import com.google.protobuf.ByteString;
import com.nimbusds.jwt.SignedJWT;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import org.example.gatewayservice.core.config.GatewayProperties;
import org.example.grpc.payment.SignedHttpRequest;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.stereotype.Component;
import org.springframework.web.ErrorResponseException;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.text.ParseException;
import java.util.Base64;
import java.util.Collections;
import java.util.List;
import java.util.stream.Stream;

/**
 * Packs up the current request the way the client signed it, for payment-service to check.
 *
 * <p>The signature is deliberately not checked here. It protects against a compromised gateway, which would skip its
 * own check. The checks below only give an honest client a clearer error.
 */
@Component
@RequiredArgsConstructor
class SignedRequestFactory {

    static final String SIGNATURE_INPUT = "Signature-Input";
    static final String SIGNATURE = "Signature";
    static final String CONTENT_DIGEST = "Content-Digest";

    /** Spring's proxy, which always leads to the current request. */
    private final HttpServletRequest request;
    private final GatewayProperties properties;

    SignedHttpRequest create(String idempotencyKey) {
        List<String> missing = Stream.of(SIGNATURE_INPUT, SIGNATURE, CONTENT_DIGEST)
                .filter(name -> request.getHeader(name) == null).toList();
        if (!missing.isEmpty()) {
            throw badRequest("Payments must be signed. Missing headers: " + String.join(", ", missing));
        }

        byte[] body = RawBodyKeeper.bodyOf(request);
        if (!header(CONTENT_DIGEST).equals("sha-256=:" + sha256(body) + ":")) {
            throw badRequest("Content-Digest must be the body's hash, in the form sha-256=:<base64>:");
        }

        return SignedHttpRequest.newBuilder()
                .setTargetUri(targetUri())
                .setIdempotencyKey(idempotencyKey)
                .setBody(ByteString.copyFrom(body))
                .setSignatureInput(header(SIGNATURE_INPUT))
                .setSignature(header(SIGNATURE))
                .setPublicKey(publicKey())
                .build();
    }

    /** Built from the configured address, like the DPoP check's: the Host header is up to the client. */
    private String targetUri() {
        String query = request.getQueryString();
        return properties.publicBaseUrl() + request.getRequestURI() + (query == null ? "" : "?" + query);
    }

    /** A header sent several times counts as one list, which payment-service then refuses as ambiguous. */
    private String header(String name) {
        return String.join(", ", Collections.list(request.getHeaders(name)));
    }

    /** From the DPoP proof, because payments are signed with the same key. PhantomTokenFilter has accepted the proof. */
    private String publicKey() {
        try {
            return SignedJWT.parse(request.getHeader("DPoP")).getHeader().getJWK().toPublicJWK().toJSONString();
        } catch (ParseException e) {
            throw new IllegalStateException("An accepted DPoP proof can't be read", e);
        }
    }

    private static ErrorResponseException badRequest(String detail) {
        return new ErrorResponseException(HttpStatus.BAD_REQUEST,
                ProblemDetail.forStatusAndDetail(HttpStatus.BAD_REQUEST, detail), null);
    }

    private static String sha256(byte[] data) {
        try {
            return Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-256").digest(data));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("Every JVM must provide SHA-256", e);
        }
    }
}
