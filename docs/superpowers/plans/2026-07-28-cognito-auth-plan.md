# Cognito Auth + URL Ownership — Implementation Plan (Index)

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Turn the backend into a stateless OAuth2 Resource Server over the existing AWS Cognito pool, and give every URL an owner so authenticated users manage only their own links.

**Architecture:** Spring Security 6 resource server validating Cognito **access tokens** via JWKS (no per-request Cognito call). Authorization decisions live in one pure `UrlAccessPolicy` component; reads are additionally narrowed by owner-scoped repository queries so a forgotten check cannot leak another user's row. Ownership is denormalised onto `urls.owner_sub` (nullable — `NULL` means shared/public).

**Tech Stack:** Java 17, Spring Boot 3.5.12, `spring-boot-starter-oauth2-resource-server`, Liquibase, PostgreSQL, Redis, Spring Batch, MapStruct, Lombok, JUnit 5 + Mockito, `spring-security-test`.

**Spec:** [`docs/superpowers/specs/2026-07-28-cognito-resource-server-design.md`](../specs/2026-07-28-cognito-resource-server-design.md)

---

## Global Constraints

Every task's requirements implicitly include this section.

- **Java 17.** Do not use Java 21 syntax. The spec's source document mentioned Java 21; the project is `<java.version>17</java.version>` and this plan does not change it.
- **Dependency versions come from the Spring Boot parent** (`3.5.12`). Never pin a version on `spring-boot-starter-oauth2-resource-server` or `spring-security-test`.
- **Cognito access tokens only.** Validate `token_use == "access"`. Access tokens have **no `aud` claim** — audience is checked against `client_id`. Never enable Spring's default audience validator.
- **Role naming:** Cognito group → `ROLE_` + `group.toUpperCase()`. The pool's `admin` group becomes `ROLE_ADMIN`. There is **no** `ROLE_USER`; "is a user" means `isAuthenticated()`.
- **`authentication.getName()` is the owner sub.** The principal-name claim stays at its default (`sub`). Never introduce a second notion of user identity.
- **`NULL` `owner_sub` means shared:** readable by every authenticated caller, writable only by `ROLE_ADMIN`.
- **404 vs 403:** return **403** only when the caller may read the row but not write it (shared rows). A row the caller may not read at all returns **404**, so the API never confirms another user's id exists.
- **Redis stays fail-open.** Every `redisTemplate` call remains wrapped in `try/catch` logging WARN and falling through, per `docs/superpowers/specs/2026-04-21-redis-fallback-design.md`. No task adds a Redis call on an authorization path.
- **`GET /{shortCode}` stays public and behaviourally unchanged.** It is the hot path.
- **Existing test style:** JUnit 5 + Mockito (`@ExtendWith(MockitoExtension.class)`, `@Mock`, `@InjectMocks`) with plain `org.junit.jupiter.api.Assertions` — matching `src/test/java/com/hhh/url/shorter_url/service/impl/UrlServiceImplTest.java`. Do **not** introduce AssertJ.
- **Commit trailer:** every commit message in this plan ends with a blank line then
  `Co-Authored-By: Claude Opus 5 (1M context) <noreply@anthropic.com>`
  The `git commit` steps show only the subject line; append the trailer each time.
- **Environment:** Windows, PowerShell. Maven wrapper is `.\mvnw` (or `./mvnw` under Git Bash). Postgres runs via `docker-compose up -d` on host port **5445**, Redis on **6379**.

---

## Required environment variables

Phases 1–4 need these on top of the existing `DB_URL` / `DB_USERNAME` / `DB_PASSWORD` / `AWS_ACCESS_KEY` / `AWS_SECRET_KEY` / `SHORTENER_SECRET_KEY`. Live values are recorded in `infra/env/command.md`:

```
COGNITO_ISSUER_URI=https://cognito-idp.ap-southeast-1.amazonaws.com/ap-southeast-1_HSVqRGDtp
COGNITO_JWKS_URI=https://cognito-idp.ap-southeast-1.amazonaws.com/ap-southeast-1_HSVqRGDtp/.well-known/jwks.json
COGNITO_CLIENT_ID=5ifnsmuli4i766ch4398fbb7pg
CORS_ALLOWED_ORIGINS=http://localhost:3000
```

Get a real access token for manual verification:

```powershell
aws cognito-idp initiate-auth --region ap-southeast-1 `
  --auth-flow USER_PASSWORD_AUTH `
  --client-id 5ifnsmuli4i766ch4398fbb7pg `
  --auth-parameters USERNAME=admin,PASSWORD=A123456
```

`admin` is in the `admin` group (→ `ROLE_ADMIN`). `user`, `manager`, and `viewer` (same password) are group-less non-admins.

---

## Phases

Execute in order. Each phase file ends with a verification gate; do not start the next phase until it passes.

| Phase | File | Deliverable |
|---|---|---|
| 1 | [phase-1-security-foundation.md](2026-07-28-cognito-auth-phase-1-security-foundation.md) | Resource server live. `/api/v1/**` returns 401 without a token; `GET /{shortCode}` and `/actuator/health` still public; `GET /api/v1/users/me` returns identity from the JWT. **No ownership yet** — any authenticated user can still manage any URL. |
| 2 | [phase-2-ownership-model.md](2026-07-28-cognito-auth-phase-2-ownership-model.md) | `owner_sub` exists on `urls` and `url_file_batches`; `CurrentUserProvider` and `UrlAccessPolicy` exist and are exhaustively unit-tested. **No behaviour change** — nothing calls the policy yet. |
| 3 | [phase-3-url-enforcement.md](2026-07-28-cognito-auth-phase-3-url-enforcement.md) | `UrlServiceImpl` stamps owners, scopes reads, splits `getById` so authorization runs outside the `url_details` cache, and asserts write permission. `UrlResponse` exposes `ownerSub`. |
| 4 | [phase-4-bulk-and-docs.md](2026-07-28-cognito-auth-phase-4-bulk-and-docs.md) | Bulk import propagates the owner through Spring Batch job parameters; `getBatchStatus` is owner-scoped; `CLAUDE.md` and `README.md` updated. |

### Dependency graph

```
Phase 1 ──► Phase 2 ──► Phase 3 ──► Phase 4
(security)   (schema +    (service      (batch +
             policy)      enforcement)   docs)
```

Phase 3 consumes `CurrentUserProvider` and `UrlAccessPolicy` from Phase 2 and `Url.ownerSub` from Phase 2. Phase 4 consumes the owner-scoped repository methods added in Phase 3.

---

## Testing note

The spec deliberately omits a testing strategy at the user's request. This plan nonetheless uses TDD for every unit that contains logic — the validators, the converter, the policy, and each changed service method — because those are the only cheap way to prove the 404-vs-403 and cache-authorization rules actually hold. Config-only tasks (dependencies, YAML, Liquibase) have no test and instead carry an explicit **verification command** whose output must be checked.

No Testcontainers integration test is added; existing `@DataJpaTest`-style coverage is out of scope. JPQL correctness is verified by application startup, which fails fast on a malformed query.

---

## Out of scope

Deliberately excluded, recorded so nobody adds them opportunistically:

- Self-signed application JWTs, refresh-token rotation, Redis token blacklist, `login_history` / `audit_log` tables, `roles`/`permissions` tables.
- A local `users` table (spec decision 7 — Cognito is the user store).
- Admin-only endpoints (`/api/v1/admin/**`) and any ownership-reassignment endpoint.
- Click analytics, rate limiting (see the separate `.claude/docs/plans/PLAN-20260724-rate-limiting.md`).
- Changing `GET /{shortCode}` to return a real 302 — it currently returns 200 with a JSON body and stays that way.
