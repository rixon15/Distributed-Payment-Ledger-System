package org.example.paymentservice.support;

import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.JWSSigner;
import com.nimbusds.jose.crypto.ECDSASigner;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.jwk.Curve;
import com.nimbusds.jose.jwk.ECKey;
import com.nimbusds.jose.jwk.JWK;
import com.nimbusds.jose.jwk.gen.ECKeyGenerator;
import org.example.paymentservice.signature.SignedRequest;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.Base64;

/** Signs payments the way a client would. Writes the signed text out in full, so it also documents the format. */
public final class SignedRequests {

    public static final String BASE_URL = "http://localhost:8080";
    /** The user's key, unless a test brings its own. */
    public static final ECKey KEY = ecKey();

    private SignedRequests() {
    }

    public static ECKey ecKey() {
        try {
            return new ECKeyGenerator(Curve.P_256).generate();
        } catch (JOSEException e) {
            throw new IllegalStateException(e);
        }
    }

    public static String thumbprint(JWK key) {
        try {
            return key.computeThumbprint().toString();
        } catch (JOSEException e) {
            throw new IllegalStateException(e);
        }
    }

    /** For tests that only need some evidence to be saved. */
    public static SignedRequest any() {
        return sign(KEY, "/v1/deposits", "key-1", "{\"amount\": \"10\", \"currency\": \"USD\"}", Instant.now());
    }

    public static SignedRequest sign(JWK key, String path, String idempotencyKey, String body, Instant created) {
        return sign(key, path, idempotencyKey, body,
                "(\"@method\" \"@target-uri\" \"content-digest\" \"idempotency-key\");created="
                        + created.getEpochSecond() + ";tag=\"payment-request\"");
    }

    /** @param params what the client says it signed. The text itself always covers the four parts in this order. */
    public static SignedRequest sign(JWK key, String path, String idempotencyKey, String body, String params) {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        String signed = """
                "@method": POST
                "@target-uri": %s
                "content-digest": sha-256=:%s:
                "idempotency-key": %s
                "@signature-params": %s""".formatted(BASE_URL + path, sha256(bytes), idempotencyKey, params);

        return new SignedRequest(BASE_URL + path, idempotencyKey, bytes, "sig1=" + params,
                "sig1=:" + signature(key, signed) + ":", key.toPublicJWK().toJSONString());
    }

    private static String signature(JWK key, String text) {
        try {
            boolean ec = key instanceof ECKey;
            JWSSigner signer = ec ? new ECDSASigner(key.toECKey()) : new RSASSASigner(key.toRSAKey());
            byte[] signature = signer.sign(new JWSHeader(ec ? JWSAlgorithm.ES256 : JWSAlgorithm.PS256),
                    text.getBytes(StandardCharsets.UTF_8)).decode();
            return Base64.getEncoder().encodeToString(signature);
        } catch (JOSEException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String sha256(byte[] data) {
        try {
            return Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-256").digest(data));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
