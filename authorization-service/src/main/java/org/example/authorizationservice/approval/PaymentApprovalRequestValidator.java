package org.example.authorizationservice.approval;

import lombok.RequiredArgsConstructor;
import org.example.authorizationservice.repository.UserRepository;
import org.springframework.security.oauth2.core.OAuth2Error;
import org.springframework.security.oauth2.server.authorization.authentication.OAuth2AuthorizationCodeRequestAuthenticationContext;
import org.springframework.security.oauth2.server.authorization.authentication.OAuth2AuthorizationCodeRequestAuthenticationException;
import org.springframework.security.oauth2.server.authorization.authentication.OAuth2AuthorizationCodeRequestAuthenticationToken;
import org.springframework.stereotype.Component;

import java.util.function.Consumer;

/** Checks an approval request when the client pushes it, so a faulty one never reaches the user. */
@Component
@RequiredArgsConstructor
public class PaymentApprovalRequestValidator implements Consumer<OAuth2AuthorizationCodeRequestAuthenticationContext> {

    private final UserRepository userRepository;

    @Override
    public void accept(OAuth2AuthorizationCodeRequestAuthenticationContext context) {
        OAuth2AuthorizationCodeRequestAuthenticationToken request = context.getAuthentication();

        try {
            PaymentApproval.of(request.getAdditionalParameters()).ifPresent(this::requireKnownReceiver);
        } catch (IllegalArgumentException e) {
            throw new OAuth2AuthorizationCodeRequestAuthenticationException(new OAuth2Error(
                    "invalid_authorization_details", PaymentApproval.PARAMETER + ": " + e.getMessage(),
                    "https://www.rfc-editor.org/rfc/rfc9396#section-5"), null);
        }
    }

    private void requireKnownReceiver(PaymentApproval approval) {
        if (approval.receiverId() != null && !userRepository.existsById(approval.receiverId())) {
            throw new IllegalArgumentException("there is no user with this receiverId");
        }
    }
}
