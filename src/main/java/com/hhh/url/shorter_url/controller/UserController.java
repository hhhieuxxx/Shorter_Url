package com.hhh.url.shorter_url.controller;

import com.hhh.url.shorter_url.common.ApiResponse;
import com.hhh.url.shorter_url.dto.response.CurrentUserResponse;
import com.hhh.url.shorter_url.security.CognitoJwtAuthenticationConverter;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

@RestController
@RequestMapping("/api/v1/users")
public class UserController {

    private static final String ROLE_ADMIN = "ROLE_ADMIN";

    @GetMapping("/me")
    public ResponseEntity<ApiResponse<CurrentUserResponse>> me(@AuthenticationPrincipal Jwt jwt,
                                                               Authentication authentication) {
        List<String> groups = jwt.getClaimAsStringList(CognitoJwtAuthenticationConverter.GROUPS_CLAIM);
        boolean admin = authentication.getAuthorities().stream()
                .map(GrantedAuthority::getAuthority)
                .anyMatch(ROLE_ADMIN::equals);

        CurrentUserResponse body = new CurrentUserResponse(
                jwt.getSubject(),
                jwt.getClaimAsString("username"),
                groups == null ? List.of() : groups,
                admin);

        return ResponseEntity.ok(ApiResponse.success(body));
    }
}
