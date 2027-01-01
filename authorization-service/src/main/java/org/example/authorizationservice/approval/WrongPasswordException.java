package org.example.authorizationservice.approval;

import lombok.Getter;
import org.springframework.security.oauth2.core.OAuth2AuthenticationException;
import org.springframework.security.oauth2.core.OAuth2ErrorCodes;

/** The approval is still open, so the user may try again. */
@Getter
public class WrongPasswordException extends OAuth2AuthenticationException {

    private final String state;

    public WrongPasswordException(String state) {
        super(OAuth2ErrorCodes.ACCESS_DENIED);
        this.state = state;
    }
}
