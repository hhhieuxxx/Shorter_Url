package com.hhh.url.shorter_url.dto.response;

import java.util.List;

/**
 * Identity of the caller, read straight from the validated access token.
 *
 * <p>{@code admin} is derived from the granted authorities rather than from {@code groups}, so the
 * {@code ROLE_ADMIN} rule lives only in
 * {@link com.hhh.url.shorter_url.security.CognitoJwtAuthenticationConverter}.
 */
public record CurrentUserResponse(
        String sub,
        String username,
        List<String> groups,
        boolean admin) {
}
