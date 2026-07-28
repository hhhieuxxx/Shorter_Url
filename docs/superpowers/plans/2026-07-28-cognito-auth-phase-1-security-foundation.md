# Phase 1 — Security Foundation

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Index:** [2026-07-28-cognito-auth-plan.md](2026-07-28-cognito-auth-plan.md) — **read its Global Constraints before starting.**

**Goal:** Make the application a stateless OAuth2 Resource Server that validates Cognito access tokens, returns JSON 401/403, keeps the redirect hot path public, and exposes `GET /api/v1/users/me`.

**Architecture:** One `SecurityFilterChain`. The `JwtDecoder` is built by hand because Cognito access tokens carry no `aud` claim — audience is enforced as `client_id`, and `token_use` is pinned to `access` so an ID token cannot be substituted. Authorities come from `cognito:groups`.

**Out of scope for this phase:** ownership. After Phase 1 any authenticated user can still read and modify any URL. That is expected and is fixed in Phase 3.

---

## File Structure

| File | Responsibility |
|---|---|
| `pom.xml` (modify) | Two new dependencies |
| `src/main/resources/application.yaml` (modify) | `app.auth.*` block |
| `config/AuthProperties.java` (create) | Typed binding for `app.auth.*` |
| `security/ClaimEqualsValidator.java` (create) | Reusable "claim must equal X" JWT validator |
| `security/CognitoJwtAuthenticationConverter.java` (create) | `cognito:groups` → `ROLE_*`; principal name = `sub` |
| `security/JsonAuthenticationEntryPoint.java` (create) | 401 as `ApiResponse` |
| `security/JsonAccessDeniedHandler.java` (create) | 403 as `ApiResponse` |
| `exception/ForbiddenException.java` (create) | Thrown by Phase 2's policy |
| `exception/GlobalExceptionHandler.java` (modify) | Map `ForbiddenException` → 403 |
| `config/SecurityConfig.java` (create) | Filter chain, `JwtDecoder`, CORS |
| `dto/response/CurrentUserResponse.java` (create) | `/users/me` payload |
| `controller/UserController.java` (create) | `GET /api/v1/users/me` |

---

## Task 1: Dependencies and configuration binding

**Files:**
- Modify: `pom.xml`
- Modify: `src/main/resources/application.yaml`
- Create: `src/main/java/com/hhh/url/shorter_url/config/AuthProperties.java`

**Interfaces:**
- Consumes: nothing.
- Produces: `AuthProperties` record with accessors `issuerUri()`, `jwksUri()`, `clientId()`, `cors()`, and nested `AuthProperties.Cors` with `allowedOrigins()` returning `List<String>`. Tasks 6 and 7 depend on these exact names.

This task is configuration only and has no unit test. Its verification is a successful compile plus the dependency appearing in the tree.

- [ ] **Step 1: Add the two dependencies to `pom.xml`**

Insert inside `<dependencies>`, after the `spring-boot-starter-validation` block. Do **not** add `<version>` — the parent manages both.

```xml
		<!-- Security: OAuth2 Resource Server (Cognito JWT validation) -->
		<dependency>
			<groupId>org.springframework.boot</groupId>
			<artifactId>spring-boot-starter-oauth2-resource-server</artifactId>
		</dependency>
		<dependency>
			<groupId>org.springframework.security</groupId>
			<artifactId>spring-security-test</artifactId>
			<scope>test</scope>
		</dependency>
```

- [ ] **Step 2: Create `AuthProperties`**

File: `src/main/java/com/hhh/url/shorter_url/config/AuthProperties.java`

```java
package com.hhh.url.shorter_url.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.List;

/**
 * Binding for {@code app.auth.*}.
 *
 * <p>Registered via {@code @EnableConfigurationProperties} on {@code SecurityConfig} rather than
 * {@code @Component}, because constructor binding on a record requires it. This deliberately differs
 * from the older setter-based {@link Base62Properties} style.
 */
@ConfigurationProperties(prefix = "app.auth")
public record AuthProperties(
        String issuerUri,
        String jwksUri,
        String clientId,
        Cors cors) {

    public record Cors(List<String> allowedOrigins) {
    }
}
```

- [ ] **Step 3: Add the `app.auth` block to `application.yaml`**

Add under the existing `app:` key, as a sibling of `batch:` and `shortener:`:

```yaml
  auth:
    issuer-uri: ${COGNITO_ISSUER_URI}
    jwks-uri: ${COGNITO_JWKS_URI}
    client-id: ${COGNITO_CLIENT_ID}
    cors:
      allowed-origins: ${CORS_ALLOWED_ORIGINS:http://localhost:3000}
```

No defaults for the first three: a missing Cognito configuration must fail startup loudly rather than silently accept nothing.

- [ ] **Step 4: Verify compilation and the dependency tree**

Run: `.\mvnw -q clean compile`
Expected: exits 0 with no output.

Run: `.\mvnw -q dependency:tree -Dincludes=org.springframework.security`
Expected: output lists `spring-security-oauth2-resource-server`, `spring-security-oauth2-jose`, `spring-security-web`, `spring-security-config`.

- [ ] **Step 5: Commit**

```bash
git add pom.xml src/main/resources/application.yaml src/main/java/com/hhh/url/shorter_url/config/AuthProperties.java
git commit -m "feat(auth): add resource server dependency and app.auth config binding"
```

---

## Task 2: Claim equality validator

**Files:**
- Create: `src/main/java/com/hhh/url/shorter_url/security/ClaimEqualsValidator.java`
- Test: `src/test/java/com/hhh/url/shorter_url/security/ClaimEqualsValidatorTest.java`

**Interfaces:**
- Consumes: nothing.
- Produces: `public ClaimEqualsValidator(String claimName, String expectedValue)` implementing `OAuth2TokenValidator<Jwt>`. Task 6 constructs two instances: `("token_use", "access")` and `("client_id", <configured client id>)`.

**Why this exists:** `JwtValidators.createDefaultWithIssuer(issuer)` checks only `iss` and timestamps. Without these two extra checks, a token minted for a *different app client in the same pool*, or a Cognito **ID token**, would authenticate successfully.

- [ ] **Step 1: Write the failing test**

File: `src/test/java/com/hhh/url/shorter_url/security/ClaimEqualsValidatorTest.java`

```java
package com.hhh.url.shorter_url.security;

import org.junit.jupiter.api.Test;
import org.springframework.security.oauth2.core.OAuth2TokenValidatorResult;
import org.springframework.security.oauth2.jwt.Jwt;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ClaimEqualsValidatorTest {

    private static Jwt jwt(Map<String, Object> claims) {
        return Jwt.withTokenValue("token")
                .header("alg", "RS256")
                .claims(c -> c.putAll(claims))
                .build();
    }

    @Test
    void succeedsWhenClaimMatches() {
        OAuth2TokenValidatorResult result = new ClaimEqualsValidator("token_use", "access")
                .validate(jwt(Map.of("token_use", "access")));

        assertFalse(result.hasErrors());
    }

    @Test
    void failsWhenClaimHasDifferentValue() {
        OAuth2TokenValidatorResult result = new ClaimEqualsValidator("token_use", "access")
                .validate(jwt(Map.of("token_use", "id")));

        assertTrue(result.hasErrors());
        assertEquals("invalid_token", result.getErrors().iterator().next().getErrorCode());
    }

    @Test
    void failsWhenClaimIsAbsent() {
        OAuth2TokenValidatorResult result = new ClaimEqualsValidator("client_id", "expected-client")
                .validate(jwt(Map.of("token_use", "access")));

        assertTrue(result.hasErrors());
    }

    @Test
    void includesClaimNameInTheErrorDescription() {
        OAuth2TokenValidatorResult result = new ClaimEqualsValidator("client_id", "expected-client")
                .validate(jwt(Map.of("client_id", "someone-elses-client")));

        assertTrue(result.getErrors().iterator().next().getDescription().contains("client_id"));
    }
}
```

- [ ] **Step 2: Run the test to verify it fails**

Run: `.\mvnw -q test -Dtest=ClaimEqualsValidatorTest`
Expected: compilation failure — `cannot find symbol: class ClaimEqualsValidator`.

- [ ] **Step 3: Write the implementation**

File: `src/main/java/com/hhh/url/shorter_url/security/ClaimEqualsValidator.java`

```java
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
```

- [ ] **Step 4: Run the test to verify it passes**

Run: `.\mvnw -q test -Dtest=ClaimEqualsValidatorTest`
Expected: PASS, 4 tests.

- [ ] **Step 5: Commit**

```bash
git add src/main/java/com/hhh/url/shorter_url/security/ClaimEqualsValidator.java src/test/java/com/hhh/url/shorter_url/security/ClaimEqualsValidatorTest.java
git commit -m "feat(auth): add claim equality JWT validator for token_use and client_id"
```

---

## Task 3: Cognito group → role converter

**Files:**
- Create: `src/main/java/com/hhh/url/shorter_url/security/CognitoJwtAuthenticationConverter.java`
- Test: `src/test/java/com/hhh/url/shorter_url/security/CognitoJwtAuthenticationConverterTest.java`

**Interfaces:**
- Consumes: nothing.
- Produces: `CognitoJwtAuthenticationConverter implements Converter<Jwt, AbstractAuthenticationToken>`, no-arg constructor, plus `public static final String GROUPS_CLAIM = "cognito:groups"`. Task 6 wires it into `oauth2ResourceServer`. Phase 2's `CurrentUserProvider` depends on its two guarantees: authorities are `ROLE_` + uppercase group, and `getName()` returns the `sub` claim.

- [ ] **Step 1: Write the failing test**

File: `src/test/java/com/hhh/url/shorter_url/security/CognitoJwtAuthenticationConverterTest.java`

```java
package com.hhh.url.shorter_url.security;

import org.junit.jupiter.api.Test;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.AuthorityUtils;
import org.springframework.security.oauth2.jwt.Jwt;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CognitoJwtAuthenticationConverterTest {

    private final CognitoJwtAuthenticationConverter converter = new CognitoJwtAuthenticationConverter();

    private static Jwt jwt(Map<String, Object> claims) {
        return Jwt.withTokenValue("token")
                .header("alg", "RS256")
                .claims(c -> c.putAll(claims))
                .build();
    }

    private Set<String> authoritiesOf(Jwt jwt) {
        return converter.convert(jwt).getAuthorities().stream()
                .map(GrantedAuthority::getAuthority)
                .collect(Collectors.toSet());
    }

    @Test
    void mapsCognitoAdminGroupToRoleAdmin() {
        Jwt jwt = jwt(Map.of("sub", "sub-1", "cognito:groups", List.of("admin")));

        assertEquals(Set.of("ROLE_ADMIN"), authoritiesOf(jwt));
    }

    @Test
    void grantsNoAuthoritiesWhenGroupsClaimIsAbsent() {
        Jwt jwt = jwt(Map.of("sub", "sub-1"));

        assertTrue(authoritiesOf(jwt).isEmpty());
    }

    @Test
    void grantsNoAuthoritiesWhenGroupsClaimIsEmpty() {
        Jwt jwt = jwt(Map.of("sub", "sub-1", "cognito:groups", List.of()));

        assertTrue(authoritiesOf(jwt).isEmpty());
    }

    @Test
    void mapsEveryGroupAndUppercasesEach() {
        Jwt jwt = jwt(Map.of("sub", "sub-1", "cognito:groups", List.of("admin", "Editor")));

        assertEquals(Set.of("ROLE_ADMIN", "ROLE_EDITOR"), authoritiesOf(jwt));
    }

    @Test
    void principalNameIsTheSubClaim() {
        Jwt jwt = jwt(Map.of("sub", "sub-42", "username", "admin", "cognito:groups", List.of("admin")));

        assertEquals("sub-42", converter.convert(jwt).getName());
    }

    @Test
    void ignoresBlankGroupNames() {
        Jwt jwt = jwt(Map.of("sub", "sub-1", "cognito:groups", List.of("admin", "  ")));

        assertEquals(Set.of("ROLE_ADMIN"), authoritiesOf(jwt));
    }

    @Test
    void producedTokenIsAuthenticated() {
        Jwt jwt = jwt(Map.of("sub", "sub-1"));

        assertTrue(converter.convert(jwt).isAuthenticated());
        assertEquals(AuthorityUtils.NO_AUTHORITIES, List.copyOf(converter.convert(jwt).getAuthorities()));
    }
}
```

- [ ] **Step 2: Run the test to verify it fails**

Run: `.\mvnw -q test -Dtest=CognitoJwtAuthenticationConverterTest`
Expected: compilation failure — `cannot find symbol: class CognitoJwtAuthenticationConverter`.

- [ ] **Step 3: Write the implementation**

File: `src/main/java/com/hhh/url/shorter_url/security/CognitoJwtAuthenticationConverter.java`

```java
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
```

- [ ] **Step 4: Run the test to verify it passes**

Run: `.\mvnw -q test -Dtest=CognitoJwtAuthenticationConverterTest`
Expected: PASS, 7 tests.

- [ ] **Step 5: Commit**

```bash
git add src/main/java/com/hhh/url/shorter_url/security/CognitoJwtAuthenticationConverter.java src/test/java/com/hhh/url/shorter_url/security/CognitoJwtAuthenticationConverterTest.java
git commit -m "feat(auth): map cognito:groups to ROLE_* authorities"
```

---

## Task 4: JSON 401 and 403 responses

**Files:**
- Create: `src/main/java/com/hhh/url/shorter_url/security/JsonAuthenticationEntryPoint.java`
- Create: `src/main/java/com/hhh/url/shorter_url/security/JsonAccessDeniedHandler.java`
- Test: `src/test/java/com/hhh/url/shorter_url/security/JsonErrorResponseTest.java`

**Interfaces:**
- Consumes: `ApiResponse.error(String)` from `com.hhh.url.shorter_url.common`.
- Produces: `JsonAuthenticationEntryPoint(ObjectMapper)` implementing `AuthenticationEntryPoint`, and `JsonAccessDeniedHandler(ObjectMapper)` implementing `AccessDeniedHandler`. Both are `@Component`. Task 6 injects them by interface type.

**Why these exist:** both run inside the security filter chain, **before** request dispatch, so `GlobalExceptionHandler` (`@RestControllerAdvice`) never sees them. Without these beans, an unauthenticated request returns an empty body and the frontend cannot distinguish it from a network failure.

- [ ] **Step 1: Write the failing test**

File: `src/test/java/com/hhh/url/shorter_url/security/JsonErrorResponseTest.java`

```java
package com.hhh.url.shorter_url.security;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.BadCredentialsException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class JsonErrorResponseTest {

    private final ObjectMapper objectMapper = new ObjectMapper();

    @Test
    void entryPointWrites401WithApiResponseShape() throws Exception {
        MockHttpServletResponse response = new MockHttpServletResponse();

        new JsonAuthenticationEntryPoint(objectMapper).commence(
                new MockHttpServletRequest(), response, new BadCredentialsException("bad token"));

        assertEquals(401, response.getStatus());
        assertTrue(response.getContentType().startsWith("application/json"));
        assertTrue(response.getContentAsString().contains("\"status\":\"ERROR\""));
        assertTrue(response.getContentAsString().contains("Authentication required"));
    }

    @Test
    void accessDeniedHandlerWrites403WithApiResponseShape() throws Exception {
        MockHttpServletResponse response = new MockHttpServletResponse();

        new JsonAccessDeniedHandler(objectMapper).handle(
                new MockHttpServletRequest(), response, new AccessDeniedException("nope"));

        assertEquals(403, response.getStatus());
        assertTrue(response.getContentType().startsWith("application/json"));
        assertTrue(response.getContentAsString().contains("\"status\":\"ERROR\""));
        assertTrue(response.getContentAsString().contains("Access denied"));
    }
}
```

- [ ] **Step 2: Run the test to verify it fails**

Run: `.\mvnw -q test -Dtest=JsonErrorResponseTest`
Expected: compilation failure — `cannot find symbol: class JsonAuthenticationEntryPoint`.

- [ ] **Step 3: Write both implementations**

File: `src/main/java/com/hhh/url/shorter_url/security/JsonAuthenticationEntryPoint.java`

```java
package com.hhh.url.shorter_url.security;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.hhh.url.shorter_url.common.ApiResponse;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.security.core.AuthenticationException;
import org.springframework.security.web.AuthenticationEntryPoint;
import org.springframework.stereotype.Component;

import java.io.IOException;

/**
 * Returns 401 in the application's standard {@code {status, message, data}} envelope.
 *
 * <p>Runs inside the security filter chain, so {@code GlobalExceptionHandler} cannot produce this
 * response.
 */
@Component
@RequiredArgsConstructor
public class JsonAuthenticationEntryPoint implements AuthenticationEntryPoint {

    private final ObjectMapper objectMapper;

    @Override
    public void commence(HttpServletRequest request,
                         HttpServletResponse response,
                         AuthenticationException authException) throws IOException {
        response.setStatus(HttpStatus.UNAUTHORIZED.value());
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        objectMapper.writeValue(response.getWriter(), ApiResponse.error("Authentication required"));
    }
}
```

File: `src/main/java/com/hhh/url/shorter_url/security/JsonAccessDeniedHandler.java`

```java
package com.hhh.url.shorter_url.security;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.hhh.url.shorter_url.common.ApiResponse;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.web.access.AccessDeniedHandler;
import org.springframework.stereotype.Component;

import java.io.IOException;

/**
 * Returns 403 in the application's standard {@code {status, message, data}} envelope.
 *
 * <p>Covers filter-chain denials only (for example the {@code denyAll} catch-all). A
 * {@code ForbiddenException} thrown from application code is handled by
 * {@code GlobalExceptionHandler} instead.
 */
@Component
@RequiredArgsConstructor
public class JsonAccessDeniedHandler implements AccessDeniedHandler {

    private final ObjectMapper objectMapper;

    @Override
    public void handle(HttpServletRequest request,
                       HttpServletResponse response,
                       AccessDeniedException accessDeniedException) throws IOException {
        response.setStatus(HttpStatus.FORBIDDEN.value());
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        objectMapper.writeValue(response.getWriter(), ApiResponse.error("Access denied"));
    }
}
```

- [ ] **Step 4: Run the test to verify it passes**

Run: `.\mvnw -q test -Dtest=JsonErrorResponseTest`
Expected: PASS, 2 tests.

- [ ] **Step 5: Commit**

```bash
git add src/main/java/com/hhh/url/shorter_url/security/JsonAuthenticationEntryPoint.java src/main/java/com/hhh/url/shorter_url/security/JsonAccessDeniedHandler.java src/test/java/com/hhh/url/shorter_url/security/JsonErrorResponseTest.java
git commit -m "feat(auth): return JSON ApiResponse for 401 and 403 filter-chain failures"
```

---

## Task 5: `ForbiddenException` and its 403 mapping

**Files:**
- Create: `src/main/java/com/hhh/url/shorter_url/exception/ForbiddenException.java`
- Modify: `src/main/java/com/hhh/url/shorter_url/exception/GlobalExceptionHandler.java`
- Test: `src/test/java/com/hhh/url/shorter_url/exception/GlobalExceptionHandlerTest.java`

**Interfaces:**
- Consumes: nothing.
- Produces: `ForbiddenException extends RuntimeException` with a `(String message)` constructor. Phase 2's `UrlAccessPolicy.assertCanWrite` throws it; Phase 3 relies on it surfacing as HTTP 403.

Mirror `BadRequestException` exactly — read it first to match style.

- [ ] **Step 1: Write the failing test**

File: `src/test/java/com/hhh/url/shorter_url/exception/GlobalExceptionHandlerTest.java`

```java
package com.hhh.url.shorter_url.exception;

import com.hhh.url.shorter_url.common.ApiResponse;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

class GlobalExceptionHandlerTest {

    private final GlobalExceptionHandler handler = new GlobalExceptionHandler();

    @Test
    void mapsForbiddenExceptionTo403() {
        ResponseEntity<ApiResponse<Object>> response =
                handler.handleForbiddenException(new ForbiddenException("Shared URLs are read-only"));

        assertEquals(HttpStatus.FORBIDDEN, response.getStatusCode());
        assertNotNull(response.getBody());
        assertEquals("ERROR", response.getBody().getStatus());
        assertEquals("Shared URLs are read-only", response.getBody().getMessage());
    }
}
```

- [ ] **Step 2: Run the test to verify it fails**

Run: `.\mvnw -q test -Dtest=GlobalExceptionHandlerTest`
Expected: compilation failure — `cannot find symbol: class ForbiddenException`.

- [ ] **Step 3: Create the exception and the handler method**

File: `src/main/java/com/hhh/url/shorter_url/exception/ForbiddenException.java`

```java
package com.hhh.url.shorter_url.exception;

/**
 * The caller is authenticated and may see the resource, but is not permitted to modify it.
 *
 * <p>Used only where a 403 does not leak information: shared ({@code owner_sub IS NULL}) rows are
 * visible to everyone, so refusing a write on one reveals nothing. A resource the caller may not
 * read at all raises {@link ResourceNotFoundException} instead.
 */
public class ForbiddenException extends RuntimeException {

    public ForbiddenException(String message) {
        super(message);
    }
}
```

In `GlobalExceptionHandler`, add this method immediately after `handleBadRequestException`:

```java
    @ExceptionHandler(ForbiddenException.class)
    public ResponseEntity<ApiResponse<Object>> handleForbiddenException(ForbiddenException ex) {
        return ResponseEntity.status(HttpStatus.FORBIDDEN)
                .body(ApiResponse.error(ex.getMessage()));
    }
```

- [ ] **Step 4: Run the test to verify it passes**

Run: `.\mvnw -q test -Dtest=GlobalExceptionHandlerTest`
Expected: PASS, 1 test.

- [ ] **Step 5: Commit**

```bash
git add src/main/java/com/hhh/url/shorter_url/exception/ForbiddenException.java src/main/java/com/hhh/url/shorter_url/exception/GlobalExceptionHandler.java src/test/java/com/hhh/url/shorter_url/exception/GlobalExceptionHandlerTest.java
git commit -m "feat(auth): add ForbiddenException mapped to HTTP 403"
```

---

## Task 6: Security filter chain, JWT decoder, and CORS

**Files:**
- Create: `src/main/java/com/hhh/url/shorter_url/config/SecurityConfig.java`
- Test: `src/test/java/com/hhh/url/shorter_url/config/SecurityFilterChainTest.java`

**Interfaces:**
- Consumes: `AuthProperties` (Task 1), `ClaimEqualsValidator` (Task 2), `CognitoJwtAuthenticationConverter` (Task 3), `JsonAuthenticationEntryPoint` / `JsonAccessDeniedHandler` (Task 4).
- Produces: beans `SecurityFilterChain`, `JwtDecoder`, `CorsConfigurationSource`. Task 7's slice test imports `SecurityConfig`.

**Two details that are easy to get wrong:**
1. `exceptionHandling(...)` **and** the `oauth2ResourceServer(...)` handlers both need the custom entry point. The resource-server handlers cover a malformed/expired token; `exceptionHandling` covers a request with no token at all and the `denyAll` catch-all. Setting only one leaves half the failures with an empty body.
2. `NimbusJwtDecoder.withJwkSetUri(...)` does **not** fetch the JWK set at startup — it fetches lazily on first decode. Startup therefore succeeds offline, and a wrong `jwks-uri` surfaces as a 401 on the first authenticated request, not a boot failure.

- [ ] **Step 1: Write the failing test**

File: `src/test/java/com/hhh/url/shorter_url/config/SecurityFilterChainTest.java`

```java
package com.hhh.url.shorter_url.config;

import com.hhh.url.shorter_url.controller.RedirectController;
import com.hhh.url.shorter_url.security.JsonAccessDeniedHandler;
import com.hhh.url.shorter_url.security.JsonAuthenticationEntryPoint;
import com.hhh.url.shorter_url.service.UrlService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.context.annotation.Import;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;

import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@WebMvcTest(controllers = RedirectController.class)
@Import({SecurityConfig.class, JsonAuthenticationEntryPoint.class, JsonAccessDeniedHandler.class})
@TestPropertySource(properties = {
        "app.auth.issuer-uri=https://issuer.example",
        "app.auth.jwks-uri=https://issuer.example/.well-known/jwks.json",
        "app.auth.client-id=test-client",
        "app.auth.cors.allowed-origins=http://localhost:3000"
})
class SecurityFilterChainTest {

    @Autowired
    private MockMvc mockMvc;

    @MockBean
    private UrlService urlService;

    // Replaces the real decoder from SecurityConfig so no JWKS fetch is attempted.
    @MockBean
    private JwtDecoder jwtDecoder;

    @Test
    void redirectEndpointIsPublic() throws Exception {
        when(urlService.redirect("abc123")).thenReturn("https://example.com");

        mockMvc.perform(get("/abc123"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data").value("https://example.com"));
    }

    @Test
    void apiRequiresAuthenticationAndReturnsJsonEnvelope() throws Exception {
        mockMvc.perform(get("/api/v1/urls"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.status").value("ERROR"))
                .andExpect(jsonPath("$.message").value("Authentication required"));
    }

    @Test
    void unknownPathIsDeniedRatherThanPubliclyReachable() throws Exception {
        mockMvc.perform(get("/some/unmapped/path"))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void healthEndpointIsPublic() throws Exception {
        // No actuator endpoint is registered in this slice, so a 404 proves the filter chain let it
        // through rather than rejecting it with 401/403.
        mockMvc.perform(get("/actuator/health"))
                .andExpect(status().isNotFound());
    }
}
```

- [ ] **Step 2: Run the test to verify it fails**

Run: `.\mvnw -q test -Dtest=SecurityFilterChainTest`
Expected: compilation failure — `cannot find symbol: class SecurityConfig`.

- [ ] **Step 3: Write the implementation**

File: `src/main/java/com/hhh/url/shorter_url/config/SecurityConfig.java`

```java
package com.hhh.url.shorter_url.config;

import com.hhh.url.shorter_url.security.ClaimEqualsValidator;
import com.hhh.url.shorter_url.security.CognitoJwtAuthenticationConverter;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.oauth2.core.DelegatingOAuth2TokenValidator;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtValidators;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.springframework.security.web.AuthenticationEntryPoint;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.access.AccessDeniedHandler;
import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.cors.CorsConfigurationSource;
import org.springframework.web.cors.UrlBasedCorsConfigurationSource;

import java.util.List;

/**
 * Stateless OAuth2 Resource Server over the project's AWS Cognito user pool.
 *
 * <p>Cognito owns login, refresh, MFA and password reset. This application only validates the
 * access token it is handed and authorizes the request; it never calls Cognito per request.
 */
@Configuration
@EnableWebSecurity
@EnableConfigurationProperties(AuthProperties.class)
public class SecurityConfig {

    @Bean
    public SecurityFilterChain securityFilterChain(HttpSecurity http,
                                                   JwtDecoder jwtDecoder,
                                                   AuthenticationEntryPoint authenticationEntryPoint,
                                                   AccessDeniedHandler accessDeniedHandler,
                                                   CorsConfigurationSource corsConfigurationSource)
            throws Exception {
        http
                .csrf(csrf -> csrf.disable())
                .cors(cors -> cors.configurationSource(corsConfigurationSource))
                .sessionManagement(session ->
                        session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .authorizeHttpRequests(auth -> auth
                        .requestMatchers(HttpMethod.OPTIONS, "/**").permitAll()
                        .requestMatchers("/actuator/health", "/actuator/health/**", "/actuator/info")
                            .permitAll()
                        .requestMatchers("/api/v1/**").authenticated()
                        .requestMatchers(HttpMethod.GET, "/{shortCode}").permitAll()
                        .anyRequest().denyAll())
                .oauth2ResourceServer(oauth2 -> oauth2
                        .jwt(jwt -> jwt
                                .decoder(jwtDecoder)
                                .jwtAuthenticationConverter(new CognitoJwtAuthenticationConverter()))
                        .authenticationEntryPoint(authenticationEntryPoint)
                        .accessDeniedHandler(accessDeniedHandler))
                // Covers requests carrying no token at all, and the denyAll catch-all. The
                // oauth2ResourceServer handlers above only cover a token that failed validation.
                .exceptionHandling(ex -> ex
                        .authenticationEntryPoint(authenticationEntryPoint)
                        .accessDeniedHandler(accessDeniedHandler));

        return http.build();
    }

    /**
     * Built by hand rather than with {@code JwtDecoders.fromIssuerLocation(...)} because Cognito
     * access tokens carry no {@code aud} claim: the audience check is {@code client_id}, and
     * {@code token_use} pins the token type so an ID token cannot be used against the API.
     */
    @Bean
    public JwtDecoder jwtDecoder(AuthProperties properties) {
        NimbusJwtDecoder decoder = NimbusJwtDecoder.withJwkSetUri(properties.jwksUri()).build();
        decoder.setJwtValidator(new DelegatingOAuth2TokenValidator<Jwt>(
                JwtValidators.createDefaultWithIssuer(properties.issuerUri()),
                new ClaimEqualsValidator("token_use", "access"),
                new ClaimEqualsValidator("client_id", properties.clientId())));
        return decoder;
    }

    @Bean
    public CorsConfigurationSource corsConfigurationSource(AuthProperties properties) {
        CorsConfiguration configuration = new CorsConfiguration();
        configuration.setAllowedOrigins(properties.cors().allowedOrigins());
        configuration.setAllowedMethods(List.of("GET", "POST", "PUT", "DELETE", "OPTIONS"));
        configuration.setAllowedHeaders(List.of("Authorization", "Content-Type"));
        // Bearer-based, not cookie-based.
        configuration.setAllowCredentials(false);

        UrlBasedCorsConfigurationSource source = new UrlBasedCorsConfigurationSource();
        source.registerCorsConfiguration("/**", configuration);
        return source;
    }
}
```

- [ ] **Step 4: Run the test to verify it passes**

Run: `.\mvnw -q test -Dtest=SecurityFilterChainTest`
Expected: PASS, 4 tests.

If `redirectEndpointIsPublic` fails with 401, the `/{shortCode}` matcher is being shadowed — confirm it is declared **after** `/api/v1/**` and that the method is `GET`.

- [ ] **Step 5: Run the whole suite to catch collateral damage**

Run: `.\mvnw -q test`
Expected: PASS. `UrlServiceImplTest` is a pure Mockito test and is unaffected by the filter chain.

- [ ] **Step 6: Commit**

```bash
git add src/main/java/com/hhh/url/shorter_url/config/SecurityConfig.java src/test/java/com/hhh/url/shorter_url/config/SecurityFilterChainTest.java
git commit -m "feat(auth): add stateless resource server filter chain, JWT decoder and CORS"
```

---

## Task 7: `GET /api/v1/users/me`

**Files:**
- Create: `src/main/java/com/hhh/url/shorter_url/dto/response/CurrentUserResponse.java`
- Create: `src/main/java/com/hhh/url/shorter_url/controller/UserController.java`
- Test: `src/test/java/com/hhh/url/shorter_url/controller/UserControllerTest.java`

**Interfaces:**
- Consumes: `SecurityConfig` (Task 6), `CognitoJwtAuthenticationConverter`'s guarantees (Task 3), `ApiResponse`.
- Produces: `CurrentUserResponse(String sub, String username, List<String> groups, boolean admin)` — a record. No later task depends on `UserController`.

`admin` is derived from the **authorities**, not from re-reading the group names, so the `ROLE_ADMIN` rule has exactly one definition (the converter).

- [ ] **Step 1: Write the failing test**

File: `src/test/java/com/hhh/url/shorter_url/controller/UserControllerTest.java`

```java
package com.hhh.url.shorter_url.controller;

import com.hhh.url.shorter_url.config.SecurityConfig;
import com.hhh.url.shorter_url.security.JsonAccessDeniedHandler;
import com.hhh.url.shorter_url.security.JsonAuthenticationEntryPoint;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.context.annotation.Import;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;

import java.util.List;

import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@WebMvcTest(controllers = UserController.class)
@Import({SecurityConfig.class, JsonAuthenticationEntryPoint.class, JsonAccessDeniedHandler.class})
@TestPropertySource(properties = {
        "app.auth.issuer-uri=https://issuer.example",
        "app.auth.jwks-uri=https://issuer.example/.well-known/jwks.json",
        "app.auth.client-id=test-client",
        "app.auth.cors.allowed-origins=http://localhost:3000"
})
class UserControllerTest {

    @Autowired
    private MockMvc mockMvc;

    @MockBean
    private JwtDecoder jwtDecoder;

    @Test
    void returnsIdentityFromTheTokenForAnAdmin() throws Exception {
        mockMvc.perform(get("/api/v1/users/me")
                        .with(jwt()
                                .jwt(builder -> builder
                                        .subject("sub-42")
                                        .claim("username", "admin")
                                        .claim("cognito:groups", List.of("admin")))
                                .authorities(new SimpleGrantedAuthority("ROLE_ADMIN"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("SUCCESS"))
                .andExpect(jsonPath("$.data.sub").value("sub-42"))
                .andExpect(jsonPath("$.data.username").value("admin"))
                .andExpect(jsonPath("$.data.groups[0]").value("admin"))
                .andExpect(jsonPath("$.data.admin").value(true));
    }

    @Test
    void reportsEmptyGroupsAndNonAdminForAGrouplessUser() throws Exception {
        mockMvc.perform(get("/api/v1/users/me")
                        .with(jwt().jwt(builder -> builder
                                .subject("sub-7")
                                .claim("username", "viewer"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.sub").value("sub-7"))
                .andExpect(jsonPath("$.data.groups").isEmpty())
                .andExpect(jsonPath("$.data.admin").value(false));
    }

    @Test
    void requiresAuthentication() throws Exception {
        mockMvc.perform(get("/api/v1/users/me"))
                .andExpect(status().isUnauthorized());
    }
}
```

- [ ] **Step 2: Run the test to verify it fails**

Run: `.\mvnw -q test -Dtest=UserControllerTest`
Expected: compilation failure — `cannot find symbol: class UserController`.

- [ ] **Step 3: Write the implementation**

File: `src/main/java/com/hhh/url/shorter_url/dto/response/CurrentUserResponse.java`

```java
package com.hhh.url.shorter_url.dto.response;

import java.util.List;

/**
 * Identity of the caller, read straight from the validated access token.
 *
 * <p>{@code admin} is derived from the granted authorities rather than from {@code groups}, so the
 * {@code ROLE_ADMIN} rule lives only in {@code CognitoJwtAuthenticationConverter}.
 */
public record CurrentUserResponse(
        String sub,
        String username,
        List<String> groups,
        boolean admin) {
}
```

File: `src/main/java/com/hhh/url/shorter_url/controller/UserController.java`

```java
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
```

- [ ] **Step 4: Run the test to verify it passes**

Run: `.\mvnw -q test -Dtest=UserControllerTest`
Expected: PASS, 3 tests.

- [ ] **Step 5: Commit**

```bash
git add src/main/java/com/hhh/url/shorter_url/dto/response/CurrentUserResponse.java src/main/java/com/hhh/url/shorter_url/controller/UserController.java src/test/java/com/hhh/url/shorter_url/controller/UserControllerTest.java
git commit -m "feat(auth): add GET /api/v1/users/me returning identity from the access token"
```

---

## Task 8: Phase gate — verify against the live Cognito pool

No code. This proves the decoder, the issuer, and the group mapping work against real tokens rather than hand-built ones.

- [ ] **Step 1: Run the full test suite**

Run: `.\mvnw -q test`
Expected: PASS, no failures.

- [ ] **Step 2: Start the dependencies and the application**

```powershell
docker-compose up -d
$env:COGNITO_ISSUER_URI = "https://cognito-idp.ap-southeast-1.amazonaws.com/ap-southeast-1_HSVqRGDtp"
$env:COGNITO_JWKS_URI   = "https://cognito-idp.ap-southeast-1.amazonaws.com/ap-southeast-1_HSVqRGDtp/.well-known/jwks.json"
$env:COGNITO_CLIENT_ID  = "5ifnsmuli4i766ch4398fbb7pg"
.\mvnw spring-boot:run
```

(The existing `DB_URL`, `DB_USERNAME`, `DB_PASSWORD`, `AWS_ACCESS_KEY`, `AWS_SECRET_KEY`, and `SHORTENER_SECRET_KEY` must also be set, as before.)

Expected: startup completes. No JWKS fetch happens yet.

- [ ] **Step 3: Confirm the public paths still work**

```powershell
curl.exe -i http://localhost:8080/actuator/health
```
Expected: `200`.

- [ ] **Step 4: Confirm `/api/v1/**` is closed**

```powershell
curl.exe -i http://localhost:8080/api/v1/urls
curl.exe -i http://localhost:8080/api/v1/storage/verify?bucketName=x&key=y
```
Expected for both: `401` with body `{"status":"ERROR","message":"Authentication required","data":null}`.

The second call is the important one — that endpoint previously handed out S3 access to anonymous callers.

- [ ] **Step 5: Confirm a real Cognito access token is accepted**

```powershell
$token = (aws cognito-idp initiate-auth --region ap-southeast-1 `
  --auth-flow USER_PASSWORD_AUTH `
  --client-id 5ifnsmuli4i766ch4398fbb7pg `
  --auth-parameters USERNAME=admin,PASSWORD=A123456 `
  | ConvertFrom-Json).AuthenticationResult.AccessToken

curl.exe -i -H "Authorization: Bearer $token" http://localhost:8080/api/v1/users/me
```
Expected: `200` with `data.sub` set to a UUID, `data.username` = `admin`, `data.groups` = `["admin"]`, `data.admin` = `true`.

- [ ] **Step 6: Confirm an ID token is rejected**

```powershell
$idToken = (aws cognito-idp initiate-auth --region ap-southeast-1 `
  --auth-flow USER_PASSWORD_AUTH `
  --client-id 5ifnsmuli4i766ch4398fbb7pg `
  --auth-parameters USERNAME=admin,PASSWORD=A123456 `
  | ConvertFrom-Json).AuthenticationResult.IdToken

curl.exe -i -H "Authorization: Bearer $idToken" http://localhost:8080/api/v1/users/me
```
Expected: `401`. This is the check that proves `token_use` validation is active — if it returns 200, the `ClaimEqualsValidator("token_use", "access")` is not wired into the decoder.

- [ ] **Step 7: Confirm a non-admin gets no admin flag**

Repeat Step 5 with `USERNAME=user`. Expected: `200`, `data.groups` = `[]`, `data.admin` = `false`.

- [ ] **Step 8: Commit any notes and proceed**

Nothing to commit if the gate passed. Continue to [Phase 2](2026-07-28-cognito-auth-phase-2-ownership-model.md).

---

## Phase 1 exit criteria

- [ ] `.\mvnw test` passes.
- [ ] `GET /{shortCode}` and `/actuator/health` reachable without a token.
- [ ] Every `/api/v1/**` path returns `401` with the `ApiResponse` envelope when unauthenticated.
- [ ] A real Cognito **access** token authenticates; a real **ID** token does not.
- [ ] `GET /api/v1/users/me` reports the correct `sub`, `username`, `groups`, and `admin` flag for both `admin` and `user`.
