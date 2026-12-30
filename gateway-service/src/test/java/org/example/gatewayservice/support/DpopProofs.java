package org.example.gatewayservice.support;

import com.nimbusds.jose.JOSEObjectType;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.JWSSigner;
import com.nimbusds.jose.crypto.ECDSASigner;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.jwk.ECKey;
import com.nimbusds.jose.jwk.JWK;
import com.nimbusds.jose.util.Base64URL;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.Date;
import java.util.UUID;

/** Builds the DPoP proofs a client would send. */
public final class DpopProofs {

    private DpopProofs() {
    }

    public static String proof(JWK key, JWSAlgorithm algorithm, String htm, String htu, Instant iat,
                               String accessToken) throws Exception {
        JWSHeader header = new JWSHeader.Builder(algorithm)
                .type(new JOSEObjectType("dpop+jwt"))
                .jwk(key.toPublicJWK())
                .build();

        byte[] tokenHash = MessageDigest.getInstance("SHA-256").digest(accessToken.getBytes(StandardCharsets.UTF_8));

        JWTClaimsSet claims = new JWTClaimsSet.Builder()
                .claim("htm", htm)
                .claim("htu", htu)
                .issueTime(Date.from(iat))
                .jwtID(UUID.randomUUID().toString())
                .claim("ath", Base64URL.encode(tokenHash).toString())
                .build();

        JWSSigner signer = key instanceof ECKey ecKey ? new ECDSASigner(ecKey) : new RSASSASigner(key.toRSAKey());

        SignedJWT jwt = new SignedJWT(header, claims);
        jwt.sign(signer);

        return jwt.serialize();
    }
}
