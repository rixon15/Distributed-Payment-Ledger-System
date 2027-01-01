package org.example.authorizationservice.approval;

import lombok.RequiredArgsConstructor;
import org.springframework.security.oauth2.server.authorization.OAuth2Authorization;
import org.springframework.security.oauth2.server.authorization.OAuth2AuthorizationService;
import org.springframework.security.oauth2.server.authorization.OAuth2TokenType;
import org.springframework.security.oauth2.server.authorization.authentication.OAuth2AccessTokenAuthenticationContext;
import org.springframework.security.oauth2.server.authorization.authentication.OAuth2AccessTokenAuthenticationToken;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

/** Tells the client what the user approved, as RFC 9396 section 7 requires. */
@Component
@RequiredArgsConstructor
public class PaymentApprovalTokenResponse implements Consumer<OAuth2AccessTokenAuthenticationContext> {

    private final OAuth2AuthorizationService authorizationService;

    @Override
    public void accept(OAuth2AccessTokenAuthenticationContext context) {
        OAuth2AccessTokenAuthenticationToken token = context.getAuthentication();
        OAuth2Authorization authorization = authorizationService.findByToken(
                token.getAccessToken().getTokenValue(), OAuth2TokenType.ACCESS_TOKEN);

        if (authorization == null) return;

        PaymentApproval.of(authorization).ifPresent(approval -> context.getAccessTokenResponse().additionalParameters(
                Map.of(PaymentApproval.PARAMETER, List.of(approval.toDetail()))));
    }
}
