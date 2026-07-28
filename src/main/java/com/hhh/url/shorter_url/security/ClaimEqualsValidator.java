package com.hhh.url.shorter_url.security;

import org.springframework.security.oauth2.core.OAuth2Error;
import org.springframework.security.oauth2.core.OAuth2TokenValidator;
import org.springframework.security.oauth2.core.OAuth2TokenValidatorResult;
import org.springframework.security.oauth2.jwt.Jwt;

/**
 * Requires a JWT claim to be present and exactly equal to an expected string value.
 *
 * <p>Needed because Cognito access tokens carry no {@code aud} claim — the audience check is done
 * against {@code client_id} — and because {@code token_use} must pin the token to {@code access} so
 * an ID token cannot be presented to the API.
 */
public class ClaimEqualsValidator implements OAuth2TokenValidator<Jwt> {

    private final String claimName;
    private final String expectedValue;

    public ClaimEqualsValidator(String claimName, String expectedValue) {
        this.claimName = claimName;
        this.expectedValue = expectedValue;
    }

    @Override
    public OAuth2TokenValidatorResult validate(Jwt token) {
        String actual = token.getClaimAsString(claimName);
        if (expectedValue.equals(actual)) {
            return OAuth2TokenValidatorResult.success();
        }
        return OAuth2TokenValidatorResult.failure(new OAuth2Error(
                "invalid_token",
                "Required claim '" + claimName + "' must equal '" + expectedValue + "'",
                null));
    }
}
