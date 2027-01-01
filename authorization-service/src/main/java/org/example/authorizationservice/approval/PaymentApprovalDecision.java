package org.example.authorizationservice.approval;

import lombok.extern.slf4j.Slf4j;
import org.springframework.security.authentication.dao.DaoAuthenticationProvider;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.AuthenticationException;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.oauth2.server.authorization.OAuth2Authorization;
import org.springframework.security.oauth2.server.authorization.authentication.OAuth2AuthorizationConsentAuthenticationContext;
import org.springframework.security.oauth2.server.authorization.authentication.OAuth2AuthorizationConsentAuthenticationToken;
import org.springframework.stereotype.Component;

import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;

/**
 * Handles the user's answer to {@link PaymentApprovalPage}. Approving takes the password even though the user is
 * logged in, because otherwise whoever has the browser session could approve with one click.
 *
 * <p>Spring's consent is meant for scopes: it is remembered, and a remembered one is added to every later answer. For
 * payments that would turn "Cancel" into an approval, so the outcome is always set here, whatever was remembered.
 */
@Slf4j
@Component
public class PaymentApprovalDecision implements Consumer<OAuth2AuthorizationConsentAuthenticationContext> {

    static final String DECISION = "decision";
    static final String APPROVE = "approve";
    static final String PASSWORD = "password";

    /** Spring needs something to have been granted. Not a scope, so tokens for approvals have none. */
    private static final SimpleGrantedAuthority APPROVED = new SimpleGrantedAuthority("PAYMENT_APPROVED");

    private final DaoAuthenticationProvider passwords;

    public PaymentApprovalDecision(UserDetailsService userDetailsService, PasswordEncoder passwordEncoder) {
        this.passwords = new DaoAuthenticationProvider(userDetailsService);
        this.passwords.setPasswordEncoder(passwordEncoder);
    }

    @Override
    public void accept(OAuth2AuthorizationConsentAuthenticationContext context) {
        OAuth2AuthorizationConsentAuthenticationToken answer = context.getAuthentication();
        OAuth2Authorization authorization = context.getAuthorization();
        Map<String, Object> form = answer.getAdditionalParameters();
        PaymentApproval payment = PaymentApproval.of(authorization)
                .orElseThrow(() -> new IllegalStateException("Only payments can be approved"));

        context.getAuthorizationConsent().authorities(Set::clear);

        // Without any authority, Spring answers the client with access_denied
        if (!APPROVE.equals(form.get(DECISION))) return;

        checkPassword(authorization.getPrincipalName(), form.get(PASSWORD), answer.getState());
        context.getAuthorizationConsent().authority(APPROVED);
        log.info("User {} approved a {} of {} {} with key {}", authorization.getPrincipalName(), payment.type(),
                payment.amount().toPlainString(), payment.currency(), payment.idempotencyKey());
    }

    private void checkPassword(String username, Object password, String state) {
        try {
            // Refuses locked and disabled users too
            passwords.authenticate(UsernamePasswordAuthenticationToken.unauthenticated(
                    username, password instanceof String text ? text : ""));
        } catch (AuthenticationException e) {
            log.warn("SECURITY: payment approval of user {} refused: {}", username, e.getMessage());
            throw new WrongPasswordException(state);
        }
    }
}
