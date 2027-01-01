package org.example.authorizationservice.support;

import com.jayway.jsonpath.JsonPath;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.jwk.JWK;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import com.sun.net.httpserver.HttpServer;
import org.springframework.http.MediaType;
import org.springframework.security.oauth2.core.AuthorizationGrantType;
import org.springframework.security.oauth2.core.ClientAuthenticationMethod;
import org.springframework.security.oauth2.jose.jws.SignatureAlgorithm;
import org.springframework.security.oauth2.server.authorization.client.RegisteredClient;
import org.springframework.security.oauth2.server.authorization.client.RegisteredClientRepository;
import org.springframework.security.oauth2.server.authorization.settings.ClientSettings;
import org.springframework.security.oauth2.server.authorization.settings.OAuth2TokenFormat;
import org.springframework.security.oauth2.server.authorization.settings.TokenSettings;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.util.MultiValueMap;
import org.springframework.web.util.UriComponentsBuilder;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.Date;
import java.util.UUID;

import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * A registered OAuth client for integration tests: it serves its own JWK Set for private_key_jwt and drives the
 * PAR, authorize and token steps through MockMvc.
 */
public final class TestOAuthClient implements AutoCloseable {

    private static final String REDIRECT_URI = "https://client.example.com/callback";
    private static final String CLIENT_ASSERTION_TYPE = "urn:ietf:params:oauth:client-assertion-type:jwt-bearer";

    private static final String CODE_VERIFIER = UUID.randomUUID() + "-" + UUID.randomUUID();

    private final MockMvc mockMvc;
    private final String clientId;
    private final RSAKey clientAssertionKey;
    private final HttpServer jwksServer;
    private final String issuer;

    public TestOAuthClient(MockMvc mockMvc, RegisteredClientRepository registeredClientRepository, String clientId)
            throws Exception {
        this.mockMvc = mockMvc;
        this.clientId = clientId;
        this.clientAssertionKey = new RSAKeyGenerator(2048).keyID(UUID.randomUUID().toString()).generate();
        this.jwksServer = startJwksServer();

        // Replaced on every run: the JWK Set URL changes with the port, and Spring test contexts share one database
        RegisteredClient existing = registeredClientRepository.findByClientId(clientId);

        registeredClientRepository.save(RegisteredClient
                .withId(existing != null ? existing.getId() : UUID.randomUUID().toString())
                .clientId(clientId)
                .clientName("Name of " + clientId)
                .clientAuthenticationMethod(ClientAuthenticationMethod.PRIVATE_KEY_JWT)
                .authorizationGrantType(AuthorizationGrantType.AUTHORIZATION_CODE)
                .redirectUri(REDIRECT_URI)
                .scope("profile")
                .clientSettings(ClientSettings.builder()
                        .requireProofKey(true)
                        .requireAuthorizationConsent(false)
                        .jwkSetUrl("http://localhost:" + jwksServer.getAddress().getPort() + "/jwks")
                        .tokenEndpointAuthenticationSigningAlgorithm(SignatureAlgorithm.PS256)
                        .build())
                .tokenSettings(TokenSettings.builder()
                        .accessTokenFormat(OAuth2TokenFormat.REFERENCE)
                        .authorizationCodeTimeToLive(Duration.ofSeconds(60))
                        .build())
                .build());

        String metadata = mockMvc.perform(get("/.well-known/oauth-authorization-server"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();

        this.issuer = JsonPath.read(metadata, "$.issuer");
    }

    public String issuer() {
        return issuer;
    }

    public String obtainAccessToken(String username, JWK dpopKey) throws Exception {
        String requestUri = requestUri(push(null));

        return JsonPath.read(redeem(authorize(requestUri, username), dpopKey), "$.access_token");
    }

    /** @param authorizationDetails a payment to approve, or null for an ordinary login */
    public ResultActions push(String authorizationDetails) throws Exception {
        MultiValueMap<String, String> body = new LinkedMultiValueMap<>();
        body.add("response_type", "code");
        body.add("client_id", clientId);
        body.add("redirect_uri", REDIRECT_URI);
        body.add("scope", "profile");
        body.add("code_challenge", codeChallenge(CODE_VERIFIER));
        body.add("code_challenge_method", "S256");
        body.add("client_assertion_type", CLIENT_ASSERTION_TYPE);
        body.add("client_assertion", clientAssertion(issuer + "/oauth2/par"));
        if (authorizationDetails != null) body.add("authorization_details", authorizationDetails);

        return mockMvc.perform(post("/oauth2/par").contentType(MediaType.APPLICATION_FORM_URLENCODED).params(body));
    }

    public String requestUri(ResultActions response) throws Exception {
        String json = response.andExpect(status().isCreated()).andReturn().getResponse().getContentAsString();

        return JsonPath.read(json, "$.request_uri");
    }

    /** @return where the browser is sent: back to the client, or to the approval page */
    public String authorize(String requestUri, String username) throws Exception {
        return mockMvc.perform(get(UriComponentsBuilder.fromPath("/oauth2/authorize")
                        .queryParam("client_id", clientId)
                        .queryParam("request_uri", requestUri)
                        .build().encode().toUri())
                        .with(user(username)))
                .andReturn().getResponse().getRedirectedUrl();
    }

    /** @return the token response */
    public String redeem(String redirectedUrl, JWK dpopKey) throws Exception {
        String tokenEndpoint = issuer + "/oauth2/token";
        String code = UriComponentsBuilder.fromUriString(redirectedUrl).build().getQueryParams().getFirst("code");

        MultiValueMap<String, String> body = new LinkedMultiValueMap<>();
        body.add("grant_type", "authorization_code");
        body.add("code", code);
        body.add("redirect_uri", REDIRECT_URI);
        body.add("code_verifier", CODE_VERIFIER);
        body.add("client_id", clientId);
        body.add("client_assertion_type", CLIENT_ASSERTION_TYPE);
        body.add("client_assertion", clientAssertion(tokenEndpoint));

        return mockMvc.perform(post("/oauth2/token")
                        .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                        .header("DPoP", DpopProofs.signedBy(dpopKey).forRequest("POST", tokenEndpoint).build())
                        .params(body))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
    }

    public void revoke(String accessToken) throws Exception {
        MultiValueMap<String, String> body = new LinkedMultiValueMap<>();
        body.add("token", accessToken);
        body.add("token_type_hint", "access_token");
        body.add("client_id", clientId);
        body.add("client_assertion_type", CLIENT_ASSERTION_TYPE);
        body.add("client_assertion", clientAssertion(issuer + "/oauth2/revoke"));

        mockMvc.perform(post("/oauth2/revoke")
                        .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                        .params(body))
                .andExpect(status().isOk());
    }

    @Override
    public void close() {
        jwksServer.stop(0);
    }

    private String clientAssertion(String audience) throws Exception {
        Instant now = Instant.now();

        SignedJWT assertion = new SignedJWT(
                new JWSHeader.Builder(JWSAlgorithm.PS256).keyID(clientAssertionKey.getKeyID()).build(),
                new JWTClaimsSet.Builder()
                        .issuer(clientId)
                        .subject(clientId)
                        .audience(audience)
                        .issueTime(Date.from(now))
                        .expirationTime(Date.from(now.plusSeconds(60)))
                        .jwtID(UUID.randomUUID().toString())
                        .build());

        assertion.sign(new RSASSASigner(clientAssertionKey));

        return assertion.serialize();
    }

    private HttpServer startJwksServer() throws Exception {
        byte[] body = new JWKSet(clientAssertionKey.toPublicJWK()).toString().getBytes(StandardCharsets.UTF_8);

        HttpServer server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
        server.createContext("/jwks", exchange -> {
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();

        return server;
    }

    private static String codeChallenge(String codeVerifier) throws Exception {
        byte[] hash = MessageDigest.getInstance("SHA-256").digest(codeVerifier.getBytes(StandardCharsets.US_ASCII));

        return Base64.getUrlEncoder().withoutPadding().encodeToString(hash);
    }
}
