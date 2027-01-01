package org.example.authorizationservice.integration.approval;

import com.jayway.jsonpath.JsonPath;
import com.nimbusds.jose.jwk.Curve;
import com.nimbusds.jose.jwk.ECKey;
import com.nimbusds.jose.jwk.gen.ECKeyGenerator;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import org.example.authorizationservice.integration.base.AbstractIntegrationTest;
import org.example.authorizationservice.service.TokenExchangeService;
import org.example.authorizationservice.support.DpopProofs;
import org.example.authorizationservice.support.TestOAuthClient;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.oauth2.server.authorization.client.RegisteredClientRepository;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.web.util.UriComponentsBuilder;

import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** From the client's request to the token payment-service gets, with a user who is already logged in. */
@SpringBootTest
@AutoConfigureMockMvc
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class PaymentApprovalIntegrationTest extends AbstractIntegrationTest {

    private static final String CLIENT = "approval-test-client";
    private static final String USER = "demo-user";
    private static final String PASSWORD = "demo-password";
    private static final String ANNA = "a0000000-0000-0000-0000-000000000001";
    private static final String TRANSFER = """
            [{"type": "transfer", "idempotencyKey": "key-1", "receiverId": "%s", "amount": "500.5", "currency": "EUR"}]
            """.formatted(ANNA);

    @Autowired
    private MockMvc mockMvc;
    @Autowired
    private RegisteredClientRepository registeredClientRepository;
    @Autowired
    private TokenExchangeService tokenExchangeService;
    @Autowired
    private JdbcTemplate jdbcTemplate;

    private TestOAuthClient client;
    private ECKey dpopKey;

    @BeforeAll
    void setUp() throws Exception {
        client = new TestOAuthClient(mockMvc, registeredClientRepository, CLIENT);
        dpopKey = new ECKeyGenerator(Curve.P_256).generate();
        insertUser(ANNA, "anna", "Anna <b>Kovács</b>");
    }

    @AfterAll
    void tearDown() {
        client.close();
    }

    @Test
    void userSeesThePayment_andTheirApprovalReachesOnlyPaymentService() throws Exception {
        String page = askFor(TRANSFER);

        show(page, USER).andExpect(status().isOk())
                .andExpect(content().string(containsString("500.50 EUR")))
                .andExpect(content().string(containsString("Anna &lt;b&gt;Kovács&lt;/b&gt;")))
                .andExpect(content().string(containsString("Name of " + CLIENT)))
                .andExpect(content().string(not(containsString("not correct"))))
                .andExpect(header().string("X-Frame-Options", "DENY"));

        String response = client.redeem(redirectOf(answer(page, USER, "approve", PASSWORD)), dpopKey);
        Map<String, Object> approved = Map.of("type", "transfer", "idempotencyKey", "key-1", "receiverId", ANNA,
                "amount", "500.5", "currency", "EUR");
        assertThat(JsonPath.<List<Map<String, Object>>>read(response, "$.authorization_details"))
                .containsExactly(approved);

        String token = JsonPath.read(response, "$.access_token");
        assertThat(exchange(token, "payment-service").getClaim("authorization_details")).isEqualTo(List.of(approved));
        assertThat(exchange(token, "ledger-service").getClaim("authorization_details")).isNull();
    }

    @Test
    void wrongPassword_approvesNothing_andCanBeCorrected() throws Exception {
        String page = askFor(TRANSFER);

        for (String wrong : new String[]{"guess", "", null}) {
            String again = redirectOf(answer(page, USER, "approve", wrong));
            assertThat(again).startsWith("/payment-approval?").doesNotContain("code=");
            show(again, USER).andExpect(status().isOk())
                    .andExpect(content().string(containsString("That password is not correct")));
        }

        assertThat(redirectOf(answer(page, USER, "approve", PASSWORD))).contains("code=");
    }

    /** Spring remembers consents. Without {@code PaymentApprovalDecision} the first answer would decide the second. */
    @Test
    void cancelling_isRefused_alsoAfterAnEarlierApproval() throws Exception {
        assertThat(redirectOf(answer(askFor(TRANSFER), USER, "approve", PASSWORD))).contains("code=");

        String page = askFor(TRANSFER);
        assertThat(redirectOf(answer(page, USER, "cancel", PASSWORD)))
                .contains("error=access_denied").doesNotContain("code=");
        show(page, USER).andExpect(status().isNotFound());

        assertThat(redirectOf(answer(askFor(TRANSFER), USER, null, PASSWORD))).contains("error=access_denied");
    }

    @Test
    void anotherUser_canNeitherSeeNorApproveIt() throws Exception {
        String page = askFor(TRANSFER);

        show(page, "anna").andExpect(status().isNotFound());
        answer(page, "anna", "approve", "anna-password").andExpect(status().isBadRequest());
    }

    @Test
    void lockedUser_cannotApprove() throws Exception {
        insertUser(UUID.randomUUID().toString(), "locked", "Locked");
        String page = client.authorize(client.requestUri(client.push(TRANSFER)), "locked");
        jdbcTemplate.update("UPDATE users SET account_non_locked = false WHERE username = 'locked'");

        assertThat(redirectOf(answer(page, "locked", "approve", "locked-password"))).doesNotContain("code=");
    }

    @Test
    void withdrawal_namesTheUsersOwnBank() throws Exception {
        String page = askFor("""
                [{"type": "withdrawal", "idempotencyKey": "key-1", "amount": "2500", "currency": "EUR"}]""");

        show(page, USER).andExpect(status().isOk())
                .andExpect(content().string(containsString("2500.00 EUR")))
                .andExpect(content().string(containsString("your own bank account")));
    }

    @Test
    void ordinaryLogin_asksForNothing_andApprovesNothing() throws Exception {
        String token = client.obtainAccessToken(USER, dpopKey);

        assertThat(exchange(token, "payment-service").getClaim("authorization_details")).isNull();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "", "null", "[]", "[null]", "{}", "not json",
            "[{\"type\": \"transfer\"}]",
            "[{\"type\": \"loan\", \"idempotencyKey\": \"k\", \"amount\": \"1\", \"currency\": \"EUR\"}]",
            // Two payments, but the page shows one
            "[{\"type\": \"withdrawal\", \"idempotencyKey\": \"k\", \"amount\": \"1\", \"currency\": \"EUR\"},"
                    + " {\"type\": \"withdrawal\", \"idempotencyKey\": \"l\", \"amount\": \"1\", \"currency\": \"EUR\"}]",
            // Read as 1 or as 900, depending on who reads it
            "[{\"type\": \"withdrawal\", \"idempotencyKey\": \"k\", \"amount\": \"1\", \"amount\": \"900\", \"currency\": \"EUR\"}]",
            // A receiver the page wouldn't show
            "[{\"type\": \"withdrawal\", \"idempotencyKey\": \"k\", \"amount\": \"1\", \"currency\": \"EUR\","
                    + " \"receiverId\": \"a0000000-0000-0000-0000-000000000001\"}]",
            "[{\"type\": \"withdrawal\", \"idempotencyKey\": \"k\", \"amount\": 1, \"currency\": \"EUR\"}]",
            "[{\"type\": \"withdrawal\", \"idempotencyKey\": \"k\", \"amount\": \"0\", \"currency\": \"EUR\"}]",
            "[{\"type\": \"withdrawal\", \"idempotencyKey\": \"k\", \"amount\": \"1e3\", \"currency\": \"EUR\"}]",
            "[{\"type\": \"withdrawal\", \"idempotencyKey\": \"k\", \"amount\": \"1\", \"currency\": \"EUR\", \"note\": \"x\"}]",
            // Nobody has this id
            "[{\"type\": \"transfer\", \"idempotencyKey\": \"k\", \"amount\": \"1\", \"currency\": \"EUR\","
                    + " \"receiverId\": \"b0000000-0000-0000-0000-000000000001\"}]"
    })
    void requestThatIsNotExactlyOneValidPayment_isRefusedAtOnce(String details) throws Exception {
        client.push(details).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("invalid_authorization_details"));
    }

    @Test
    void metadataNamesWhatCanBeApproved() throws Exception {
        for (String document : List.of("oauth-authorization-server", "openid-configuration")) {
            String metadata = mockMvc.perform(get("/.well-known/" + document))
                    .andReturn().getResponse().getContentAsString();
            assertThat(JsonPath.<List<String>>read(metadata, "$.authorization_details_types_supported"))
                    .containsExactlyInAnyOrder("transfer", "withdrawal");
        }
    }

    /** @return the page's URL */
    private String askFor(String details) throws Exception {
        String url = client.authorize(client.requestUri(client.push(details)), USER);
        assertThat(url).contains("/payment-approval?");
        return url;
    }

    private ResultActions show(String url, String username) throws Exception {
        URI uri = URI.create(url);
        return mockMvc.perform(get(URI.create(uri.getRawPath() + "?" + uri.getRawQuery())).with(user(username)));
    }

    private ResultActions answer(String page, String username, String decision, String password) throws Exception {
        String state = UriComponentsBuilder.fromUriString(page).build().getQueryParams().getFirst("state");
        var request = post("/oauth2/authorize").with(user(username)).contentType(MediaType.APPLICATION_FORM_URLENCODED)
                .param("client_id", CLIENT)
                .param("state", URLDecoder.decode(state, StandardCharsets.UTF_8));
        if (decision != null) request.param("decision", decision);
        if (password != null) request.param("password", password);
        return mockMvc.perform(request);
    }

    private static String redirectOf(ResultActions result) throws Exception {
        return result.andExpect(status().isSeeOther()).andReturn().getResponse().getRedirectedUrl();
    }

    private JWTClaimsSet exchange(String token, String audience) throws Exception {
        return SignedJWT.parse(tokenExchangeService.exchange(token,
                        DpopProofs.signedBy(dpopKey).forAccessToken(token).build(), audience)
                .getResolved().getAccessToken()).getJWTClaimsSet();
    }

    private void insertUser(String id, String username, String displayName) {
        jdbcTemplate.update("""
                INSERT INTO users (id, username, display_name, password_hash, enabled, account_non_locked,
                                   account_non_expired, credentials_non_expired, created_at, updated_at)
                VALUES (?::uuid, ?, ?, ?, true, true, true, true, now(), now()) ON CONFLICT DO NOTHING
                """, id, username, displayName, "{noop}" + username + "-password");
    }
}
