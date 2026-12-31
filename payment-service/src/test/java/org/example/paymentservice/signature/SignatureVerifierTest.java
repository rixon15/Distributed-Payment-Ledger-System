package org.example.paymentservice.signature;

import com.nimbusds.jose.jwk.Curve;
import com.nimbusds.jose.jwk.JWK;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.gen.ECKeyGenerator;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;

import static org.assertj.core.api.Assertions.*;
import static org.example.paymentservice.support.SignedRequests.*;

class SignatureVerifierTest {

    private static final Instant NOW = Instant.parse("2026-12-31T12:00:00Z");
    private static final String BODY = "{\"amount\": \"10\", \"currency\": \"USD\"}";
    private static final String COVERED = "(\"@method\" \"@target-uri\" \"content-digest\" \"idempotency-key\")";
    private static final String CREATED = ";created=" + NOW.getEpochSecond();
    private static final String TAG = ";tag=\"payment-request\"";

    private final SignatureVerifier verifier = new SignatureVerifier(
            new SignedRequestProperties(BASE_URL + "/", Duration.ofSeconds(60)), Clock.fixed(NOW, ZoneOffset.UTC));

    private static SignedRequest valid() {
        return sign(KEY, "/v1/deposits", "key-1", BODY, NOW);
    }

    private static SignedRequest withParams(String params) {
        return sign(KEY, "/v1/deposits", "key-1", BODY, params);
    }

    @Test
    void acceptsBothKeyTypes() throws Exception {
        RSAKey rsaKey = new RSAKeyGenerator(2048).generate();

        assertAccepted(valid(), KEY);
        assertAccepted(sign(rsaKey, "/v1/deposits", "key-1", BODY, NOW), rsaKey);
        assertAccepted(withParams(COVERED + CREATED + ";keyid=\"" + thumbprint(KEY) + "\"" + TAG), KEY);
    }

    /** Everything a compromised gateway could try with one signed payment. */
    @Test
    void refusesAnyChangeToWhatWasSigned() {
        SignedRequest r = valid();
        byte[] otherBody = BODY.replace("10", "99").getBytes(StandardCharsets.UTF_8);

        assertRefused(new SignedRequest(r.targetUri(), r.idempotencyKey(), otherBody, r.signatureInput(),
                r.signature(), r.publicKey()), "doesn't match");
        assertRefused(new SignedRequest(r.targetUri(), "key-2", r.body(), r.signatureInput(),
                r.signature(), r.publicKey()), "doesn't match");
        assertRefused(new SignedRequest(BASE_URL + "/v1/withdrawals", r.idempotencyKey(), r.body(),
                r.signatureInput(), r.signature(), r.publicKey()), "doesn't match");
        String later = r.signatureInput().replace(CREATED, ";created=" + (NOW.getEpochSecond() + 1));
        assertRefused(new SignedRequest(r.targetUri(), r.idempotencyKey(), r.body(), later,
                r.signature(), r.publicKey()), "doesn't match");
    }

    @Test
    void refusesAnotherKey_evenWithACorrectSignature() {
        JWK attacker = ecKey();

        assertRefused(sign(attacker, "/v1/deposits", "key-1", BODY, NOW), "isn't the access token's key");
        assertThatThrownBy(() -> verifier.verify(valid(), null)).isInstanceOf(InvalidSignatureException.class);

        // The user's key named, but signed by another
        SignedRequest forged = sign(attacker, "/v1/deposits", "key-1", BODY, NOW);
        assertRefused(new SignedRequest(forged.targetUri(), forged.idempotencyKey(), forged.body(),
                forged.signatureInput(), forged.signature(), KEY.toPublicJWK().toJSONString()), "doesn't match");
    }

    @Test
    void refusesUnsupportedAndMalformedKeys() throws Exception {
        JWK p384 = new ECKeyGenerator(Curve.P_384).generate();
        SignedRequest r = valid();

        SignedRequest unsupported = new SignedRequest(r.targetUri(), r.idempotencyKey(), r.body(), r.signatureInput(),
                r.signature(), p384.toPublicJWK().toJSONString());
        assertThatThrownBy(() -> verifier.verify(unsupported, thumbprint(p384)))
                .isInstanceOf(InvalidSignatureException.class).hasMessageContaining("doesn't match");

        for (String key : new String[]{"", "{}", "not json", "{\"kty\":\"EC\",\"crv\":\"P-256\",\"x\":\"AA\",\"y\":\"AA\"}"}) {
            assertThatThrownBy(() -> verifier.verify(new SignedRequest(r.targetUri(), r.idempotencyKey(), r.body(),
                    r.signatureInput(), r.signature(), key), thumbprint(KEY)))
                    .isInstanceOf(InvalidSignatureException.class);
        }
    }

    @Test
    void acceptsOnlyRecentSignatures() {
        assertAccepted(sign(KEY, "/v1/deposits", "key-1", BODY, NOW.minusSeconds(60)), KEY);
        assertAccepted(sign(KEY, "/v1/deposits", "key-1", BODY, NOW.plusSeconds(60)), KEY);

        assertRefused(sign(KEY, "/v1/deposits", "key-1", BODY, NOW.minusSeconds(61)), "older than 60 seconds");
        assertRefused(sign(KEY, "/v1/deposits", "key-1", BODY, NOW.plusSeconds(61)), "older than 60 seconds");
    }

    /** All correctly signed, so only the rule itself refuses them. */
    @ParameterizedTest
    @ValueSource(strings = {
            "(\"@method\" \"@target-uri\" \"content-digest\")",                                         // too little
            "(\"@method\" \"@target-uri\" \"content-digest\" \"content-digest\")",                      // one twice
            "(\"@method\" \"@target-uri\" \"content-digest\" \"idempotency-key\" \"idempotency-key\")",
            "(\"@method\" \"@target-uri\" \"content-digest\" \"idempotency-key\" \"date\")",            // too much
            "()"
    })
    void refusesOtherCoverage(String components) {
        assertThatThrownBy(() -> verifier.verify(withParams(components + CREATED + TAG), thumbprint(KEY)))
                .isInstanceOf(InvalidSignatureException.class);
    }

    @Test
    void refusesUnexpectedParameters() {
        assertRefused(withParams(COVERED + TAG), "when it was created");
        assertRefused(withParams(COVERED + ";created=\"now\"" + TAG), "when it was created");
        assertRefused(withParams(COVERED + CREATED), "tag");
        assertRefused(withParams(COVERED + CREATED + ";tag=\"login\""), "tag");
        assertRefused(withParams(COVERED + CREATED + CREATED + TAG), "twice");
        assertRefused(withParams(COVERED + CREATED + TAG + ";keyid=\"other\""), "keyid");
        assertRefused(withParams(COVERED + CREATED + TAG + ";alg=\"hmac-sha256\""), "only have the parameters");
        assertRefused(withParams(COVERED + CREATED + TAG + ";expires=1"), "only have the parameters");
        assertRefused(withParams(COVERED + CREATED + " " + TAG), "malformed");
        assertRefused(withParams(COVERED + CREATED + TAG + ", sig2=()"), "malformed");
    }

    @Test
    void refusesMalformedOrMismatchedHeaders() {
        SignedRequest r = valid();

        for (String[] headers : new String[][]{
                {"", ""},
                {r.signatureInput(), ""},
                {"", r.signature()},
                {r.signatureInput(), r.signature().replace("sig1", "sig2")},
                {r.signatureInput(), "sig1=:AAAA:"},
                {r.signatureInput(), "sig1=:A:"},
                {r.signatureInput(), r.signature() + ", " + r.signature()}}) {
            assertThatThrownBy(() -> verifier.verify(new SignedRequest(r.targetUri(), r.idempotencyKey(), r.body(),
                    headers[0], headers[1], r.publicKey()), thumbprint(KEY)))
                    .as("%s %s", headers[0], headers[1]).isInstanceOf(InvalidSignatureException.class);
        }
    }

    @Test
    void onlyThePublicPartOfAKeyIsKept() {
        assertThat(SignatureVerifier.essentialKey(KEY.toJSONString()))
                .contains("\"x\"", "\"y\"").doesNotContain("\"d\"");
    }

    private void assertAccepted(SignedRequest request, JWK tokenKey) {
        assertThatCode(() -> verifier.verify(request, thumbprint(tokenKey))).doesNotThrowAnyException();
    }

    private void assertRefused(SignedRequest request, String reason) {
        assertThatThrownBy(() -> verifier.verify(request, thumbprint(KEY)))
                .isInstanceOf(InvalidSignatureException.class).hasMessageContaining(reason);
    }
}
