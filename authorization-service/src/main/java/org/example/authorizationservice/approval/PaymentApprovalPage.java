package org.example.authorizationservice.approval;

import lombok.RequiredArgsConstructor;
import org.example.authorizationservice.model.UserEntity;
import org.example.authorizationservice.repository.UserRepository;
import org.springframework.http.HttpStatus;
import org.springframework.security.oauth2.core.endpoint.OAuth2ParameterNames;
import org.springframework.security.oauth2.server.authorization.OAuth2Authorization;
import org.springframework.security.oauth2.server.authorization.OAuth2AuthorizationService;
import org.springframework.security.oauth2.server.authorization.OAuth2TokenType;
import org.springframework.security.oauth2.server.authorization.client.RegisteredClient;
import org.springframework.security.oauth2.server.authorization.client.RegisteredClientRepository;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.server.ResponseStatusException;

import java.math.BigDecimal;
import java.security.Principal;

/**
 * Shows the user what they are about to approve. Served from here and not by the client, so a compromised client can't
 * show one payment and request another. The form goes to Spring's authorization endpoint, which calls
 * {@link PaymentApprovalDecision}.
 */
@Controller
@RequiredArgsConstructor
public class PaymentApprovalPage {

    public static final String PATH = "/payment-approval";

    private static final OAuth2TokenType STATE = new OAuth2TokenType(OAuth2ParameterNames.STATE);

    private final OAuth2AuthorizationService authorizationService;
    private final RegisteredClientRepository registeredClientRepository;
    private final UserRepository userRepository;

    @GetMapping(PATH)
    public String show(@RequestParam String state, @RequestParam(required = false) String error, Principal user,
                       Model model) {
        OAuth2Authorization authorization = authorizationService.findByToken(state, STATE);

        // The same answer for both, so that nobody can find out about other people's payments
        if (authorization == null || !authorization.getPrincipalName().equals(user.getName())) {
            throw notFound();
        }

        PaymentApproval payment = PaymentApproval.of(authorization).orElseThrow(PaymentApprovalPage::notFound);
        RegisteredClient client = registeredClientRepository.findById(authorization.getRegisteredClientId());
        if (client == null) throw notFound();

        model.addAttribute("transfer", payment.receiverId() != null);
        model.addAttribute("receiver", receiverName(payment));
        model.addAttribute("amount", readable(payment.amount()) + " " + payment.currency());
        model.addAttribute("clientId", client.getClientId());
        model.addAttribute("clientName", client.getClientName());
        model.addAttribute("username", user.getName());
        model.addAttribute("state", state);
        model.addAttribute("wrongPassword", error != null);
        return "payment-approval";
    }

    private String receiverName(PaymentApproval payment) {
        if (payment.receiverId() == null) return null;

        return userRepository.findById(payment.receiverId()).map(UserEntity::getDisplayName)
                .orElseThrow(PaymentApprovalPage::notFound);
    }

    /** 500 and 500.5 as 500.00 and 500.50. Never rounds. */
    private static String readable(BigDecimal amount) {
        return amount.setScale(Math.max(2, amount.stripTrailingZeros().scale())).toPlainString();
    }

    private static ResponseStatusException notFound() {
        return new ResponseStatusException(HttpStatus.NOT_FOUND);
    }
}
