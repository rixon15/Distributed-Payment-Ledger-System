package org.example.paymentservice.signature;

/**
 * A client's HTTP request as passed on by the gateway. Nothing in it can be trusted before
 * {@link SignatureVerifier} has accepted it.
 *
 * @param targetUri      full URL the client called
 * @param idempotencyKey the {@code Idempotency-Key} header
 * @param body           the exact bytes of the body
 * @param signatureInput the {@code Signature-Input} header: what was signed, and when
 * @param signature      the {@code Signature} header
 * @param publicKey      the client's public key as a JWK
 */
@SuppressWarnings("java:S6218") // never compared
public record SignedRequest(
        String targetUri,
        String idempotencyKey,
        byte[] body,
        String signatureInput,
        String signature,
        String publicKey
) {
}
