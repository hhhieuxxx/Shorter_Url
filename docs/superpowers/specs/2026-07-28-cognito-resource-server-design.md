# Design: Cognito Resource Server + URL Ownership

**Date:** 2026-07-28
**Status:** Approved
**Author:** Claude Code

---

## Problem

The application has no authentication. `pom.xml` contains no Spring Security dependency, so every
endpoint is publicly reachable — including `POST /api/v1/storage/presigned-url`, which hands any
anonymous caller a presigned S3 PUT URL against the project bucket.

A Cognito user pool is already provisioned (`infra/cognito/`) and live: pool
`ap-southeast-1_HSVqRGDtp`, app client `5ifnsmuli4i766ch4398fbb7pg`, one group `admin`, four seeded
users. Nothing in the backend consumes it.

---

## Goal

1. The backend becomes a stateless OAuth2 Resource Server that validates Cognito-issued **access
   tokens** via JWKS. Cognito keeps ownership of login, refresh, MFA, and password reset; the
   backend never re-implements them and never calls Cognito per request.
2. URLs gain an owner. An authenticated user manages their own links; the pre-existing seeded links
   remain visible to everyone as a shared set.
3. The public redirect hot path (`GET /{shortCode}`) stays unauthenticated and unchanged.

Non-goals: self-signed application JWTs, refresh-token rotation, a Redis token blacklist,
`login_history` / `audit_log` tables, a `roles`/`permissions` schema. Roles come from the token.

---

## Scope Note: Testing

A testing strategy was deliberately excluded from this spec at the user's request. The
implementation plan may add tests, but no test design is specified here.

---

## Decisions

| # | Decision | Rationale |
|---|---|---|
| 1 | Security layer **and** ownership in one change | Ownership without auth is meaningless; auth without ownership leaves every authenticated user able to edit every link. |
| 2 | Validate the **access token**, not the ID token | Standard OAuth2. Consequence: no `email` claim is available. |
| 3 | `urls.owner_sub` nullable; **NULL = shared/public** | No pool-specific `sub` baked into a migration; the V4 seed rows stay useful as a shared demo set. |
| 4 | Public: `GET /{shortCode}`, `/actuator/health/**`, `/actuator/info`. Authenticated: all of `/api/v1/**` | Closes the open S3 presign hole. No admin-only endpoints yet. |
| 5 | `getById` authorizes **outside** the cache, fetches **inside** it | Prevents a cross-user read via a warm `url_details` entry. |
| 6 | Enforcement via scoped repository queries + a `UrlAccessPolicy` component | A forgotten check cannot silently return another user's row. |
| 7 | **No `users` table** | Ownership is denormalised onto `urls.owner_sub`; with access-token-only validation the table would store `cognito_sub` + `username`, both already in every JWT. |

---

## Architecture

```
Next.js ──login/refresh──► AWS Cognito (user pool, hosted UI or USER_PASSWORD_AUTH)
   │                             │
   │  Authorization: Bearer      │ JWKS (cached in-process by NimbusJwtDecoder)
   ▼                             ▼
Spring Boot ── SecurityFilterChain ── UrlAccessPolicy ── PostgreSQL / Redis
```

No per-request network call to Cognito. `NimbusJwtDecoder` fetches and caches the JWK set.

---

## Section 1 — Security Layer

### Dependencies

| Artifact | Scope | Version |
|---|---|---|
| `spring-boot-starter-oauth2-resource-server` | compile | managed by parent 3.5.12 |
| `spring-security-test` | test | managed by parent 3.5.12 |

### `SecurityConfig`

A single `SecurityFilterChain`:

- `sessionManagement(SessionCreationPolicy.STATELESS)`
- `csrf.disable()` — bearer-only, no cookies
- `cors(c -> c.configurationSource(corsConfigurationSource()))`
- `authorizeHttpRequests`:
  - `permitAll` — `GET /{shortCode}`, `/actuator/health/**`, `/actuator/info`
  - `authenticated` — `/api/v1/**`
  - `anyRequest().denyAll()` — a new endpoint fails **closed**, not open
- `oauth2ResourceServer(o -> o.jwt(j -> j.decoder(...).jwtAuthenticationConverter(...))
   .authenticationEntryPoint(...).accessDeniedHandler(...))`

`permitAll` on `GET /{shortCode}` matches a single path segment only, so it cannot shadow
`/api/v1/**` or `/actuator/health`.

### `JwtDecoder` — why the defaults are not enough

Cognito **access tokens carry no `aud` claim** (they carry `client_id` instead). Spring's default
audience validator would therefore reject every token, and
`JwtValidators.createDefaultWithIssuer(issuer)` alone validates only `iss` and timestamps — meaning
a token minted for *any* app client in the pool, or an **ID token**, would be accepted.

The decoder is built explicitly:

```
NimbusJwtDecoder.withJwkSetUri(props.jwksUri()).build()
  .setJwtValidator(new DelegatingOAuth2TokenValidator<>(
      JwtValidators.createDefaultWithIssuer(props.issuerUri()),
      claimEquals("token_use", "access"),
      claimEquals("client_id", props.clientId())))
```

Both custom validators are small `OAuth2TokenValidator<Jwt>` implementations returning
`OAuth2TokenValidatorResult.failure(new OAuth2Error("invalid_token", ...))` on mismatch.

### `CognitoJwtAuthenticationConverter`

- Reads the `cognito:groups` claim (a JSON string array; absent for users in no group).
- Maps each group to `ROLE_` + `group.toUpperCase()` — so Cognito's `admin` becomes `ROLE_ADMIN`.
- Leaves the principal-name claim at its default, `sub`. **`authentication.getName()` is therefore
  the owner sub**, and no custom principal type is needed.
- **No synthetic `ROLE_USER`.** "Is a user" is expressed as `isAuthenticated()`; the pool issues no
  `User` group, and inventing a role the IdP never mints invites drift between Cognito and the app.

### Error responses

`AuthenticationEntryPoint` (401) and `AccessDeniedHandler` (403) serialise
`ApiResponse.error(message)` with the injected Jackson `ObjectMapper`, so auth failures match the
`{status, message, data}` shape used everywhere else.

These beans are required because both run **inside the filter chain, before** dispatch — so
`GlobalExceptionHandler` (`@RestControllerAdvice`) never sees them.

A new `ForbiddenException` thrown from `UrlAccessPolicy` *does* reach `GlobalExceptionHandler`, which
gains a handler mapping it to **403**.

### Configuration

`@ConfigurationProperties("app.auth")` record `AuthProperties(String issuerUri, String jwksUri,
String clientId, Cors cors)` with `Cors(List<String> allowedOrigins)`.

```yaml
app:
  auth:
    issuer-uri: ${COGNITO_ISSUER_URI}
    jwks-uri: ${COGNITO_JWKS_URI}
    client-id: ${COGNITO_CLIENT_ID}
    cors:
      allowed-origins: ${CORS_ALLOWED_ORIGINS:http://localhost:3000}
```

Live values for local development are recorded in `infra/env/command.md` and emitted by the
Terraform outputs `issuer_uri`, `jwks_uri`, `client_id`.

### CORS

A `CorsConfigurationSource` bean: origins from `app.auth.cors.allowed-origins`, methods
`GET/POST/PUT/DELETE/OPTIONS`, headers `Authorization` and `Content-Type`,
`allowCredentials(false)` — the flow is bearer-based, not cookie-based.

---

## Section 2 — Ownership Model

### Migration `V5__add_url_owner.sql`

Registered in `baseline-master.xml` after `V4`.

```sql
ALTER TABLE urls ADD COLUMN owner_sub VARCHAR(64);
CREATE INDEX idx_urls_owner_sub ON urls (owner_sub);

ALTER TABLE url_file_batches ADD COLUMN owner_sub VARCHAR(64);
CREATE INDEX idx_url_file_batches_owner_sub ON url_file_batches (owner_sub);
```

No backfill. The ~40 V4 seed rows keep `owner_sub = NULL` and become the shared set.

`Url` gains `ownerSub`; `Url.createNew(...)` takes it as a parameter so a row cannot be constructed
without an explicit owner decision. `UrlFileBatches` gains `ownerSub` (Lombok `@Builder` already
covers it).

### Visibility rules

| Row | Non-admin read | Non-admin write | Admin (read/write) |
|---|---|---|---|
| `owner_sub = jwt.sub` | allow | allow | allow |
| `owner_sub IS NULL` (shared) | allow | **403** | allow |
| `owner_sub` = another sub | **404** | **404** | allow |

The 404-vs-403 split is deliberate: **403 only where the caller can see the row but may not change
it**. A row the caller cannot read at all returns 404, so the API never confirms that another user's
id exists.

### Components

- `CurrentUserProvider` — reads `SecurityContextHolder` once, returns
  `CurrentUser(String sub, boolean admin)`. `admin` is `ROLE_ADMIN` present in the authorities.
- `UrlAccessPolicy` — pure logic over `(CurrentUser, OwnerRef)`. Exposes `canRead` / `canWrite` and
  `assertCanRead` / `assertCanWrite`, throwing `ResourceNotFoundException` / `ForbiddenException`
  per the table above. No Spring context required to exercise every cell.
- `OwnerRef(long id, String ownerSub)` — projection record.

### Repository additions (`UrlRepository`)

| Method | Purpose |
|---|---|
| `Optional<OwnerRef> findOwnerRefById(long id)` — `select new com.hhh.url.shorter_url.dto.projection.OwnerRef(u.id, u.ownerSub) from Url u where u.id = :id` (JPQL constructor expressions require the fully-qualified name) | Cheap pre-cache authorization probe. Empty `Optional` → 404; present with `ownerSub == null` → shared. |
| `Page<Url> findVisibleTo(String sub, Pageable p)` — `where u.ownerSub = :sub or u.ownerSub is null` | Non-admin list. |
| `Optional<Url> findByOriginalUrlAndCustomAliasIsNullAndOwnerSub(String url, String sub)` | Per-owner de-dup, no alias. |
| `List<Url> findByOriginalUrlInAndCustomAliasIsNullAndOwnerSub(Collection<String> urls, String sub)` | Per-owner bulk de-dup for the batch writer. |

`findByCustomAlias` / `findByCustomAliasIn` stay **global** — `short_code` is a global namespace.

### `UrlServiceImpl` changes

| Method | Change |
|---|---|
| `create()` | Stamp `ownerSub` from `CurrentUserProvider`. No-alias branch uses the owner-scoped de-dup lookup. Alias branch: if `findByCustomAlias` finds a row whose `originalUrl` matches **but whose `ownerSub` differs** (including shared/NULL rows), throw `BadRequestException("Custom alias already in use")` rather than reusing it. |
| `getById()` | Split across two beans. `UrlServiceImpl.getById()` does `findOwnerRefById` → `assertCanRead`, then delegates to a **new `UrlDetailsReader` component** whose single method carries `@Cacheable("url_details", key = "#id")` and performs the fetch + mapping. A separate bean rather than a self-reference: an internal `this.method()` call never passes through the Spring proxy, so the annotation would be silently inert. |
| `getAll()` | Admin → `findAll(pageable)`. Non-admin → `findVisibleTo(sub, pageable)`. |
| `update()`, `delete()` | `findOwnerRefById` → `assertCanWrite` before any mutation. Existing `@CacheEvict` and Redis `url_redirect` invalidation unchanged. |
| `redirect()` | **Unchanged.** Public, owner-agnostic; the `url_redirect` cache needs no owner dimension. |
| `getTemplate()` | Unchanged logic, now behind `authenticated()`. |

The Redis fail-open behaviour documented in `docs/superpowers/specs/2026-04-21-redis-fallback-design.md`
is preserved throughout — no new Redis call is added on any authorization path.

### De-dup consequence

Before this change `create()` de-duplicated globally, so if user B shortened a URL user A had already
shortened, B was handed **A's row** — which B could then not see in their own list. De-dup is now
scoped to rows the caller owns; shared (`NULL`-owner) rows are never reused. Each user gets their own
short code for the same target. Custom-alias uniqueness remains global, so a cross-user alias
collision is still a 400.

---

## Section 3 — Batch / Async Owner Propagation

`jobLauncher.run()` hands the job to `AsyncConfig`'s `batchExecutor`. `SecurityContextHolder` is
thread-local and is **not** propagated, so the owner must be captured in the request thread and
carried as a job parameter.

### Capture

`BulkUrlServiceImpl.createBatch()` (request thread, security context populated):

- reads `CurrentUserProvider`, stamps `ownerSub` on the `UrlFileBatches` record,
- adds `.addString("ownerSub", sub)` to the `JobParametersBuilder`.

The existing `.addLong("timestamp", System.currentTimeMillis())` already makes every job instance
unique, so an extra identifying parameter cannot cause `JobInstanceAlreadyCompleteException`.

### Consume

`UrlBatchJobConfig.urlBatchItemWriter(...)` is already `@StepScope`, so it gains
`@Value("#{jobParameters['ownerSub']}") String ownerSub` and passes it to the writer's constructor —
the same pattern `urlExcelItemReader` uses for `objectStoragePath` and `urlBatchItemProcessor` for
`batchId`. New rows in `persistPendingRecords` get `url.setOwnerSub(ownerSub)`.

### De-dup case table (revised)

| Case | Condition | Outcome |
|---|---|---|
| A | No alias, `originalUrl` already exists **for this owner** | Reuse existing row |
| B | Alias given, alias exists, same `originalUrl`, **same owner** | Reuse existing row |
| C | Alias given, alias exists, and either `originalUrl` differs **or the owner differs** (including shared rows) | FAILED — "Custom alias '…' is already used by a different URL" |
| D | Everything else | Insert new row with `owner_sub = ownerSub` |

Case A's lookup becomes `findByOriginalUrlInAndCustomAliasIsNullAndOwnerSub(...)`; the alias lookup
stays global but reuse additionally requires an owner match. The writer keeps its constant
four-batch-operations-per-chunk property — both lookups merely gain a predicate.

### Batch status ownership

`getBatchStatus(batchId)` is scoped to owner-or-admin, returning 404 otherwise, using the new
`url_file_batches.owner_sub`. Batch UUIDs are unguessable, so this is defence in depth rather than a
closed hole — but leaving one endpoint outside the ownership model is the kind of inconsistency that
gets copied. `url_file_batch_records` needs nothing; it is reachable only through its parent batch.

---

## Section 4 — Current User Endpoint and API Surface

### `GET /api/v1/users/me`

New `UserController` returning `ApiResponse<CurrentUserResponse>`:

```
CurrentUserResponse(String sub, String username, List<String> groups, boolean admin)
```

Built entirely from the validated `Jwt` — no DB access, no Cognito call. `groups` is the raw
`cognito:groups` claim (empty list when absent); `admin` is the derived convenience flag, so the
frontend can render admin affordances without decoding the token itself.

### No `users` table

Rejected, and worth recording: ownership is denormalised onto `urls.owner_sub`, so nothing joins to a
user row. Because only access tokens are validated, there is no `email` to store — the table would
hold `cognito_sub` and `username`, both already present in every request. Its only real cost is
negative: a lazy upsert has to run on *some* request, and running it per authenticated request adds a
DB round-trip (or a Redis "seen subs" cache to avoid one) to persist facts already in hand. Cognito
is the user store. Add a local table when something Cognito cannot hold appears — per-user quotas,
plan tiers, display preferences.

### `UrlResponse` gains `ownerSub`

`null` for shared rows. Safe to expose: a non-admin only ever receives their own rows plus
`NULL`-owner shared rows, so no other user's sub can reach them. It lets the frontend distinguish
"mine, editable" from "shared, read-only" without a second call — which the 403-on-shared-write rule
otherwise makes discoverable only by attempting a write and failing.

### Resulting endpoint matrix

| Method | Path | Access |
|---|---|---|
| `GET` | `/{shortCode}` | Public |
| `GET` | `/actuator/health/**`, `/actuator/info` | Public |
| `GET` | `/api/v1/users/me` | Authenticated |
| `POST` | `/api/v1/urls` | Authenticated — owner stamped |
| `GET` | `/api/v1/urls` | Authenticated — own + shared; admin sees all |
| `GET` | `/api/v1/urls/{id}` | Authenticated — own or shared; else 404 |
| `PUT` `DELETE` | `/api/v1/urls/{id}` | Authenticated — own only; shared → 403; other's → 404 |
| `GET` | `/api/v1/urls/template` | Authenticated |
| `POST` | `/api/v1/bulk` | Authenticated — owner stamped on batch and rows |
| `GET` | `/api/v1/bulk/{batchId}` | Authenticated — own batch or admin; else 404 |
| `POST` | `/api/v1/storage/presigned-url` | Authenticated (was public — S3 write access) |
| `GET` | `/api/v1/storage/verify` | Authenticated |
| anything else | — | `denyAll` |

---

## New and Modified Files

**New**

| File | Purpose |
|---|---|
| `config/SecurityConfig.java` | Filter chain, JWT decoder, CORS |
| `config/AuthProperties.java` | `app.auth.*` binding |
| `security/CognitoJwtAuthenticationConverter.java` | `cognito:groups` → `ROLE_*` |
| `security/CurrentUserProvider.java` | `SecurityContextHolder` → `CurrentUser` |
| `security/CurrentUser.java` | `(sub, admin)` record |
| `security/UrlAccessPolicy.java` | Read/write rules |
| `security/JsonAuthenticationEntryPoint.java` | 401 as `ApiResponse` |
| `security/JsonAccessDeniedHandler.java` | 403 as `ApiResponse` |
| `exception/ForbiddenException.java` | → 403 |
| `dto/response/CurrentUserResponse.java` | `/users/me` payload |
| `dto/projection/OwnerRef.java` | Owner probe projection |
| `service/UrlDetailsReader.java` | `@Cacheable` detail fetch, called after authorization |
| `controller/UserController.java` | `GET /api/v1/users/me` |
| `db/changelog/V5__add_url_owner.sql` | Migration |

**Modified**

| File | Change |
|---|---|
| `pom.xml` | Two dependencies |
| `application.yaml` | `app.auth.*` block |
| `db/changelog/baseline-master.xml` | Include `V5` |
| `model/Url.java` | `ownerSub` field, `createNew` signature |
| `model/batch/UrlFileBatches.java` | `ownerSub` field |
| `repository/UrlRepository.java` | Four methods |
| `service/impl/UrlServiceImpl.java` | Owner stamping, scoped reads, split `getById`, write assertions |
| `service/impl/BulkUrlServiceImpl.java` | Owner capture, `ownerSub` job parameter, scoped `getBatchStatus` |
| `batch/config/UrlBatchJobConfig.java` | `ownerSub` job parameter into the writer |
| `batch/writer/UrlBatchItemWriter.java` | Owner stamping, owner-scoped Case A/B |
| `dto/response/UrlResponse.java` | `ownerSub` field |
| `exception/GlobalExceptionHandler.java` | `ForbiddenException` → 403 |
| `mapper/UrlMapper.java` | Map `ownerSub` (MapStruct — verify no `updateEntityFromRequest` path can overwrite it) |

---

## Risks

| Risk | Mitigation |
|---|---|
| `updateEntityFromRequest` overwriting `ownerSub` via MapStruct | `UrlRequest` has no `ownerSub` field; confirm the generated mapper ignores it, and mark it explicitly if MapStruct's unmapped-target policy allows drift. |
| `@Cacheable` moved to a collaborator but still not caching | `UrlDetailsReader` is a distinct bean, so the call is proxied by construction; verify a second `getById` for the same id issues no second full query. |
| Existing dev-DB rows becoming shared and thus admin-write-only | Intended per decision 3. Any row a user wants to own must be re-created, or `owner_sub` set directly in the database — no endpoint reassigns ownership. |
| `denyAll` catch-all breaking an undiscovered endpoint | The endpoint matrix above enumerates every current mapping; anything omitted returns 403 rather than failing open. |
