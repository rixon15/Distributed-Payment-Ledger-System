package org.example.paymentservice.signature;

import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.ECDSAVerifier;
import com.nimbusds.jose.crypto.RSASSAVerifier;
import com.nimbusds.jose.jwk.ECKey;
import com.nimbusds.jose.jwk.JWK;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.util.Base64URL;
import com.nimbusds.jose.util.JSONObjectUtils;
import org.jspecify.annotations.Nullable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.text.ParseException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Checks that the user's own key signed exactly this request (RFC 9421, HTTP Message Signatures), so that a
 * compromised gateway can't change, multiply or keep back a payment.
 *
 * <p>Accepts one strict form instead of everything the RFC allows. Whatever this class doesn't understand is refused,
 * because ignoring it would mean ignoring something the client meant to say.
 */
@Component
public class SignatureVerifier {

    /**
     * What must be signed, and nothing else may be:
     * <ul>
     *   <li>method and URL, because a deposit and a withdrawal have identical bodies;</li>
     *   <li>the body, by its hash;</li>
     *   <li>the idempotency key, because a new one would pay again.</li>
     * </ul>
     */
    private static final Set<String> COMPONENTS =
            Set.of("\"@method\"", "\"@target-uri\"", "\"content-digest\"", "\"idempotency-key\"");

    /** Says what the signature is for, so that one the same key made for another purpose can't be passed off as this. */
    static final String TAG = "payment-request";

    private static final Pattern SIGNATURE_INPUT = Pattern.compile("""
            (?<label>[a-z][a-z0-9_-]{0,63})=(?<params>\\((?<components>[a-z"@ -]{1,200})\\)(?<rest>;[\\x20-\\x7E]{1,400}))""");
    private static final Pattern PARAMETER = Pattern.compile("""
            ;(?<name>[a-z]{1,20})=(?:(?<number>\\d{1,12})|"(?<text>[A-Za-z0-9_-]{1,100})")""");
    private static final Pattern SIGNATURE = Pattern.compile(
            "(?<label>[a-z][a-z0-9_-]{0,63})=:(?<value>[A-Za-z0-9+/]{1,2000}={0,2}):");

    private final Duration maxAge;
    private final Clock clock;

    @Autowired
    public SignatureVerifier(SignedRequestProperties properties) {
        this(properties, Clock.systemUTC());
    }

    SignatureVerifier(SignedRequestProperties properties, Clock clock) {
        this.maxAge = properties.maxAge();
        this.clock = clock;
    }

    /**
     * @param tokenKeyThumbprint thumbprint of the key the caller's token is bound to, as stated by
     *                           authorization-service. This is what links the signature to the user.
     * @throws InvalidSignatureException if any check fails
     */
    public void verify(SignedRequest request, @Nullable String tokenKeyThumbprint) {
        Matcher input = SIGNATURE_INPUT.matcher(request.signatureInput());
        Matcher signature = SIGNATURE.matcher(request.signature());

        if (!input.matches()) throw new InvalidSignatureException("Signature-Input is malformed");
        if (!signature.matches()) throw new InvalidSignatureException("Signature is malformed");
        if (!input.group("label").equals(signature.group("label"))) {
            throw new InvalidSignatureException("Signature and Signature-Input must have the same label");
        }

        List<String> components = List.of(input.group("components").split(" ", -1));
        if (components.size() != COMPONENTS.size() || !COMPONENTS.equals(Set.copyOf(components))) {
            throw new InvalidSignatureException(
                    "The signature must cover exactly @method, @target-uri, content-digest and idempotency-key");
        }

        checkParameters(parameters(input.group("rest")), tokenKeyThumbprint);

        String signed = signatureBase(request, components, input.group("params"));

        if (!isSignedBy(boundKey(request.publicKey(), tokenKeyThumbprint), signed, signature.group("value"))) {
            throw new InvalidSignatureException("The signature doesn't match the request");
        }
    }

    private void checkParameters(Map<String, String> parameters, @Nullable String tokenKeyThumbprint) {
        if (!Set.of("created", "tag", "keyid").containsAll(parameters.keySet())) {
            throw new InvalidSignatureException("Signature-Input may only have the parameters created, tag and keyid");
        }
        if (!TAG.equals(parameters.get("tag"))) {
            throw new InvalidSignatureException("The signature's tag must be \"" + TAG + "\"");
        }
        if (parameters.containsKey("keyid") && !parameters.get("keyid").equals(tokenKeyThumbprint)) {
            throw new InvalidSignatureException("keyid must be the thumbprint of the access token's key");
        }

        String created = parameters.get("created");
        if (created == null || !created.matches("\\d+")) {
            throw new InvalidSignatureException("The signature must say when it was created");
        }

        Instant createdAt = Instant.ofEpochSecond(Long.parseLong(created));
        Instant now = clock.instant();
        // Without this, a payment could be held back and sent when it suits someone else
        if (createdAt.isBefore(now.minus(maxAge)) || createdAt.isAfter(now.plus(maxAge))) {
            throw new InvalidSignatureException("The signature must not be older than " + maxAge.toSeconds()
                    + " seconds. Sign again, with the same Idempotency-Key.");
        }
    }

    private static Map<String, String> parameters(String text) {
        Map<String, String> parameters = new HashMap<>();
        Matcher parameter = PARAMETER.matcher(text);
        int end = 0;

        while (end < text.length()) {
            // Each one must begin where the last one ended, so nothing in between is skipped
            if (!parameter.find(end) || parameter.start() != end) {
                throw new InvalidSignatureException("Signature-Input is malformed");
            }
            String value = parameter.group("number") != null ? parameter.group("number") : parameter.group("text");
            if (parameters.put(parameter.group("name"), value) != null) {
                throw new InvalidSignatureException("Signature-Input has a parameter twice");
            }
            end = parameter.end();
        }
        return parameters;
    }

    /** RFC 9421 section 2.5: the text the client signed, rebuilt from what we received. */
    private static String signatureBase(SignedRequest request, List<String> components, String signatureParams) {
        StringBuilder base = new StringBuilder();

        for (String component : components) {
            base.append(component).append(": ").append(switch (component) {
                case "\"@method\"" -> "POST";
                case "\"@target-uri\"" -> request.targetUri();
                // Calculated from the body we act on. The client's own header would only prove what it claims.
                case "\"content-digest\"" -> "sha-256=:" + sha256(request.body()) + ":";
                case "\"idempotency-key\"" -> request.idempotencyKey();
                default -> throw new IllegalStateException("Unexpected component");
            }).append('\n');
        }

        return base.append("\"@signature-params\": ").append(signatureParams).toString();
    }

    /** The key comes from the gateway, so it only counts if authorization-service vouches for it in the token. */
    private static JWK boundKey(String publicKey, @Nullable String tokenKeyThumbprint) {
        try {
            JWK key = JWK.parse(publicKey);
            if (!key.computeThumbprint().toString().equals(tokenKeyThumbprint)) {
                throw new InvalidSignatureException("The signing key isn't the access token's key");
            }
            return key;
        } catch (ParseException | JOSEException | IllegalArgumentException _) {
            throw new InvalidSignatureException("The public key is malformed");
        }
    }

    /** The key decides the algorithm, never the request. Same two as for DPoP proofs. */
    private static boolean isSignedBy(JWK key, String signed, String signature) {
        byte[] data = signed.getBytes(StandardCharsets.UTF_8);

        try {
            Base64URL value = Base64URL.encode(Base64.getDecoder().decode(signature));
            return switch (key) {
                case ECKey ecKey -> new ECDSAVerifier(ecKey).verify(new JWSHeader(JWSAlgorithm.ES256), data, value);
                case RSAKey rsaKey -> new RSASSAVerifier(rsaKey).verify(new JWSHeader(JWSAlgorithm.PS256), data, value);
                default -> false;
            };
        } catch (JOSEException | IllegalArgumentException _) {
            return false;
        }
    }

    /** Only what identifies the key, so no private part or attached text can end up in the database. */
    public static String essentialKey(String publicKey) {
        try {
            return JSONObjectUtils.toJSONString(JWK.parse(publicKey).getRequiredParams());
        } catch (ParseException e) {
            throw new IllegalArgumentException("Not a JWK", e);
        }
    }

    private static String sha256(byte[] data) {
        try {
            return Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-256").digest(data));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("Every JVM must provide SHA-256", e);
        }
    }
}
