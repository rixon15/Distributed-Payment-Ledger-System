package org.example.gatewayservice.auth;

import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.jwk.Curve;
import com.nimbusds.jose.jwk.ECKey;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.gen.ECKeyGenerator;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import org.example.gatewayservice.auth.exception.DpopValidationException;
import org.example.gatewayservice.support.DpopProofs;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;


class DpopProofValidatorTest {

    private static final String OPAQUE_TOKEN = "opaque-test-token";
    private static final String HTTP_METHOD = "GET";
    private static final String HTTP_URI = "https://gateway.internal/balance";

    private ECKey ecJwk;
    private DpopProofValidator validator;

    @BeforeEach
    void setUp() throws Exception {
        ecJwk = new ECKeyGenerator(Curve.P_256).generate();
        validator = new DpopProofValidator();
    }

    @Test
    void validate_succeeds_forWellFormedProof() throws Exception {
        String proof = DpopProofs.proof(ecJwk, JWSAlgorithm.ES256, HTTP_METHOD, HTTP_URI, Instant.now(), OPAQUE_TOKEN);

        String jti = validator.validate(new DpopValidationRequest(
                proof, ecJwk.toPublicJWK().computeThumbprint().toString(), HTTP_METHOD, HTTP_URI, OPAQUE_TOKEN));

        assertThat(jti).isNotBlank();
    }

    @Test
    void validate_rejects_whenJktDoesNotMatch() throws Exception {
        String proof = DpopProofs.proof(ecJwk, JWSAlgorithm.ES256, HTTP_METHOD, HTTP_URI, Instant.now(), OPAQUE_TOKEN);

        assertThatThrownBy(() -> validator.validate(new DpopValidationRequest(
                proof, "wrong-thumbprint", HTTP_METHOD, HTTP_URI, OPAQUE_TOKEN)))
                .isInstanceOf(DpopValidationException.class);
    }

    @Test
    void validate_rejects_tamperedSignature() throws Exception {
        String proof = DpopProofs.proof(ecJwk, JWSAlgorithm.ES256, HTTP_METHOD, HTTP_URI, Instant.now(), OPAQUE_TOKEN);
        String tampered = proof.substring(0, proof.length() - 4) + "abcd";

        assertThatThrownBy(() -> validator.validate(new DpopValidationRequest(
                tampered, ecJwk.toPublicJWK().computeThumbprint().toString(), HTTP_METHOD, HTTP_URI, OPAQUE_TOKEN)))
                .isInstanceOf(DpopValidationException.class);
    }

    @Test
    void validate_rejects_htmMismatch() throws Exception {
        String proof = DpopProofs.proof(ecJwk, JWSAlgorithm.ES256, HTTP_METHOD, HTTP_URI, Instant.now(), OPAQUE_TOKEN);

        assertThatThrownBy(() -> validator.validate(new DpopValidationRequest(
                proof, ecJwk.toPublicJWK().computeThumbprint().toString(), "POST", HTTP_URI, OPAQUE_TOKEN)))
                .isInstanceOf(DpopValidationException.class);
    }

    @Test
    void validate_rejects_staleProof() throws Exception {
        String proof = DpopProofs.proof(ecJwk, JWSAlgorithm.ES256, HTTP_METHOD, HTTP_URI, Instant.now().minusSeconds(300), OPAQUE_TOKEN);

        assertThatThrownBy(() -> validator.validate(new DpopValidationRequest(
                proof, ecJwk.toPublicJWK().computeThumbprint().toString(), HTTP_METHOD, HTTP_URI, OPAQUE_TOKEN)))
                .isInstanceOf(DpopValidationException.class);
    }

    @Test
    void validate_rejects_athMismatch() throws Exception {
        String proof = DpopProofs.proof(ecJwk, JWSAlgorithm.ES256, HTTP_METHOD, HTTP_URI, Instant.now(), "different-opaque-token");

        assertThatThrownBy(() -> validator.validate(new DpopValidationRequest(
                proof, ecJwk.toPublicJWK().computeThumbprint().toString(), HTTP_METHOD, HTTP_URI, OPAQUE_TOKEN)))
                .isInstanceOf(DpopValidationException.class);
    }

    @Test
    void validate_acceptsPs256_butRejectsRs256_withTheSameKey() throws Exception {
        RSAKey rsaJwk = new RSAKeyGenerator(2048).generate();
        String jkt = rsaJwk.computeThumbprint().toString();
        String ps256 = DpopProofs.proof(rsaJwk, JWSAlgorithm.PS256, HTTP_METHOD, HTTP_URI, Instant.now(), OPAQUE_TOKEN);
        String rs256 = DpopProofs.proof(rsaJwk, JWSAlgorithm.RS256, HTTP_METHOD, HTTP_URI, Instant.now(), OPAQUE_TOKEN);

        assertThat(validator.validate(new DpopValidationRequest(ps256, jkt, HTTP_METHOD, HTTP_URI, OPAQUE_TOKEN)))
                .isNotBlank();
        assertThatThrownBy(() -> validator.validate(new DpopValidationRequest(
                rs256, jkt, HTTP_METHOD, HTTP_URI, OPAQUE_TOKEN)))
                .isInstanceOf(DpopValidationException.class)
                .hasMessageContaining("algorithm");
    }
}
