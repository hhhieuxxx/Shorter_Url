package com.hhh.url.shorter_url.security;

import org.springframework.core.convert.converter.Converter;
import org.springframework.security.authentication.AbstractAuthenticationToken;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Locale;

/**
 * Builds the {@link JwtAuthenticationToken} for a validated Cognito access token.
 *
 * <p>Two guarantees the rest of the application relies on:
 * <ul>
 *   <li>Each entry of the {@code cognito:groups} claim becomes {@code ROLE_} + the uppercased group
 *       name, so the pool's {@code admin} group is {@code ROLE_ADMIN}. No synthetic role is added
 *       for group-less users — being authenticated is sufficient.</li>
 *   <li>The principal name is the {@code sub} claim, so {@code authentication.getName()} is the
 *       value stored in {@code urls.owner_sub}.</li>
 * </ul>
 */
public class CognitoJwtAuthenticationConverter implements Converter<Jwt, AbstractAuthenticationToken> {

    public static final String GROUPS_CLAIM = "cognito:groups";

    private static final String ROLE_PREFIX = "ROLE_";

    @Override
    public AbstractAuthenticationToken convert(Jwt jwt) {
        return new JwtAuthenticationToken(jwt, authorities(jwt), jwt.getSubject());
    }

    private Collection<GrantedAuthority> authorities(Jwt jwt) {
        List<String> groups = jwt.getClaimAsStringList(GROUPS_CLAIM);
        if (groups == null || groups.isEmpty()) {
            return List.of();
        }
        Collection<GrantedAuthority> authorities = new ArrayList<>(groups.size());
        for (String group : groups) {
            if (group == null || group.isBlank()) {
                continue;
            }
            authorities.add(new SimpleGrantedAuthority(ROLE_PREFIX + group.toUpperCase(Locale.ROOT)));
        }
        return authorities;
    }
}
