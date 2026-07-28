# Phase 2 — Ownership Model

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Index:** [2026-07-28-cognito-auth-plan.md](2026-07-28-cognito-auth-plan.md) — **read its Global Constraints before starting.**
**Prerequisite:** Phase 1 complete and its exit criteria met.

**Goal:** Put `owner_sub` in the schema and build the two components that decide access — with no behaviour change yet.

**Architecture:** Ownership is denormalised onto `urls.owner_sub` and `url_file_batches.owner_sub`, both nullable, where `NULL` means *shared*. `CurrentUserProvider` turns the security context into a `CurrentUser(sub, admin)`. `UrlAccessPolicy` is pure logic over `(CurrentUser, OwnerRef)` and owns the entire 404-vs-403 decision. Nothing calls the policy in this phase — Phase 3 wires it in.

**Why the phase ends without behaviour change:** the policy is the security-critical piece. Landing it alone, fully tested, means Phase 3's review can focus on wiring rather than on re-arguing the rules.

---

## File Structure

| File | Responsibility |
|---|---|
| `src/main/resources/db/changelog/V5__add_url_owner.sql` (create) | Add both `owner_sub` columns and their indexes |
| `src/main/resources/db/changelog/baseline-master.xml` (modify) | Include `V5` |
| `model/Url.java` (modify) | `ownerSub` field |
| `model/batch/UrlFileBatches.java` (modify) | `ownerSub` field |
| `security/CurrentUser.java` (create) | `(sub, admin)` value object |
| `security/CurrentUserProvider.java` (create) | Security context → `CurrentUser` |
| `dto/projection/OwnerRef.java` (create) | `(id, ownerSub)` projection + `isShared()` |
| `security/UrlAccessPolicy.java` (create) | `canRead`/`canWrite`/`assertCanRead`/`assertCanWrite` |

**Deliberately deferred to Phase 3:** the `Url.createNew(...)` signature change. Adding the `ownerSub` parameter here would leave `UrlServiceImpl`'s two call sites with nothing sensible to pass. Both change together in Phase 3, so the tree never holds a placeholder value.

---

## Task 1: Schema and entity fields

**Files:**
- Create: `src/main/resources/db/changelog/V5__add_url_owner.sql`
- Modify: `src/main/resources/db/changelog/baseline-master.xml`
- Modify: `src/main/java/com/hhh/url/shorter_url/model/Url.java`
- Modify: `src/main/java/com/hhh/url/shorter_url/model/batch/UrlFileBatches.java`

**Interfaces:**
- Consumes: nothing.
- Produces: `Url.getOwnerSub()` / `Url.setOwnerSub(String)` and `UrlFileBatches.getOwnerSub()` / `setOwnerSub(String)` (both via existing Lombok `@Getter`/`@Setter`); `UrlFileBatches.builder().ownerSub(...)` via the existing `@Builder`. Phase 3 and Phase 4 use all of these.

Migration and entity fields are one task: the column without the field passes `ddl-auto: validate` (an unmapped column is allowed), but the field without the column fails it. Only together are they verifiable.

Existing changelog conventions, confirmed against `V1`–`V4`: plain SQL files with no Liquibase header, each `<include>`d from `baseline-master.xml`; `V3` uses `IF NOT EXISTS`, so do the same. **Never edit an already-applied changeset** — Liquibase checksums them.

- [ ] **Step 1: Write the migration**

File: `src/main/resources/db/changelog/V5__add_url_owner.sql`

```sql
ALTER TABLE urls ADD COLUMN IF NOT EXISTS owner_sub VARCHAR(64);
CREATE INDEX IF NOT EXISTS idx_urls_owner_sub ON urls (owner_sub);

ALTER TABLE url_file_batches ADD COLUMN IF NOT EXISTS owner_sub VARCHAR(64);
CREATE INDEX IF NOT EXISTS idx_url_file_batches_owner_sub ON url_file_batches (owner_sub);
```

No backfill and no `NOT NULL`: the ~40 rows seeded by `V4` keep `owner_sub = NULL` and thereby become the shared set that every authenticated user can read. `VARCHAR(64)` comfortably holds a Cognito `sub` (a 36-character UUID).

- [ ] **Step 2: Register it in `baseline-master.xml`**

Add as the last `<include>`, after `V4`:

```xml
    <include file="V5__add_url_owner.sql" relativeToChangelogFile="true"/>
```

- [ ] **Step 3: Add the entity fields**

In `model/Url.java`, after the `tags` field:

```java
    /** Cognito {@code sub} of the owner. {@code null} means the row is shared with every user. */
    @Column(name = "owner_sub", length = 64)
    private String ownerSub;
```

In `model/batch/UrlFileBatches.java`, after the `failedRecords` field:

```java
    /** Cognito {@code sub} of the user who launched the import. */
    @Column(name = "owner_sub", length = 64)
    private String ownerSub;
```

Both classes already carry Lombok `@Getter`/`@Setter`, so no accessors are written by hand. `UrlFileBatches` also has `@Builder`, which picks the new field up automatically.

- [ ] **Step 4: Verify the migration applies and Hibernate validation passes**

```powershell
docker-compose up -d
.\mvnw spring-boot:run
```

Expected in the log: a Liquibase line for `V5__add_url_owner.sql`, then normal startup. Because `spring.jpa.hibernate.ddl-auto: validate`, a mismatch between the column name and the `@Column` mapping aborts startup with `Schema-validation: missing column [owner_sub]` — so a clean start *is* the verification.

Stop the app (Ctrl+C).

- [ ] **Step 5: Confirm the column and the shared seed rows**

```powershell
docker exec -it postgres_db psql -U postgres -d shorten_url -c "\d urls"
docker exec -it postgres_db psql -U postgres -d shorten_url -c "SELECT count(*) AS shared_rows FROM urls WHERE owner_sub IS NULL;"
```

Expected: `owner_sub | character varying(64)` present in the table description, `idx_urls_owner_sub` listed under Indexes, and `shared_rows` equal to the current row count of `urls` (every pre-existing row is shared).

- [ ] **Step 6: Commit**

```bash
git add src/main/resources/db/changelog/V5__add_url_owner.sql src/main/resources/db/changelog/baseline-master.xml src/main/java/com/hhh/url/shorter_url/model/Url.java src/main/java/com/hhh/url/shorter_url/model/batch/UrlFileBatches.java
git commit -m "feat(auth): add nullable owner_sub to urls and url_file_batches"
```

---

## Task 2: `CurrentUser` and `CurrentUserProvider`

**Files:**
- Create: `src/main/java/com/hhh/url/shorter_url/security/CurrentUser.java`
- Create: `src/main/java/com/hhh/url/shorter_url/security/CurrentUserProvider.java`
- Test: `src/test/java/com/hhh/url/shorter_url/security/CurrentUserProviderTest.java`

**Interfaces:**
- Consumes: the two guarantees of `CognitoJwtAuthenticationConverter` (Phase 1 Task 3) — `getName()` is the `sub`, and `ROLE_ADMIN` is present for pool group `admin`.
- Produces: `record CurrentUser(String sub, boolean admin)`, and `@Component CurrentUserProvider` with a single method `CurrentUser require()`. Phase 3's `UrlServiceImpl` and Phase 4's `BulkUrlServiceImpl` both call `require()`.

**The non-obvious part:** an `AnonymousAuthenticationToken` reports `isAuthenticated() == true`. Checking only that flag would yield `CurrentUser("anonymousUser", false)` and silently stamp `"anonymousUser"` into `owner_sub`. The anonymous case must be rejected explicitly.

`require()` throws `IllegalStateException`, not `ForbiddenException`: every caller sits behind `authenticated()` in the filter chain, so an empty context is a wiring bug and deserves a 500, not a 403 that looks like a normal authorization outcome.

- [ ] **Step 1: Write the failing test**

File: `src/test/java/com/hhh/url/shorter_url/security/CurrentUserProviderTest.java`

```java
package com.hhh.url.shorter_url.security;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.AuthorityUtils;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CurrentUserProviderTest {

    private final CurrentUserProvider provider = new CurrentUserProvider();

    @AfterEach
    void clearContext() {
        SecurityContextHolder.clearContext();
    }

    private static void authenticateAs(String sub, String... authorities) {
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(
                        sub, "n/a", AuthorityUtils.createAuthorityList(authorities)));
    }

    @Test
    void readsSubFromThePrincipalName() {
        authenticateAs("sub-42");

        assertEquals("sub-42", provider.require().sub());
    }

    @Test
    void isNotAdminWithoutRoleAdmin() {
        authenticateAs("sub-42");

        assertFalse(provider.require().admin());
    }

    @Test
    void isAdminWhenRoleAdminIsGranted() {
        authenticateAs("sub-42", "ROLE_ADMIN");

        assertTrue(provider.require().admin());
    }

    @Test
    void isNotAdminForAnUnrelatedRole() {
        authenticateAs("sub-42", "ROLE_EDITOR");

        assertFalse(provider.require().admin());
    }

    @Test
    void throwsWhenThereIsNoAuthentication() {
        SecurityContextHolder.clearContext();

        assertThrows(IllegalStateException.class, provider::require);
    }

    @Test
    void throwsForAnonymousAuthentication() {
        SecurityContextHolder.getContext().setAuthentication(
                new AnonymousAuthenticationToken("key", "anonymousUser",
                        List.of(new SimpleGrantedAuthority("ROLE_ANONYMOUS"))));

        assertThrows(IllegalStateException.class, provider::require);
    }
}
```

- [ ] **Step 2: Run the test to verify it fails**

Run: `.\mvnw -q test -Dtest=CurrentUserProviderTest`
Expected: compilation failure — `cannot find symbol: class CurrentUserProvider`.

- [ ] **Step 3: Write the implementation**

File: `src/main/java/com/hhh/url/shorter_url/security/CurrentUser.java`

```java
package com.hhh.url.shorter_url.security;

/**
 * The authenticated caller, reduced to the only two facts authorization needs.
 *
 * @param sub   Cognito {@code sub} — the value stored in {@code urls.owner_sub}
 * @param admin whether {@code ROLE_ADMIN} was granted
 */
public record CurrentUser(String sub, boolean admin) {
}
```

File: `src/main/java/com/hhh/url/shorter_url/security/CurrentUserProvider.java`

```java
package com.hhh.url.shorter_url.security;

import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;

/**
 * Reads the authenticated caller out of the security context.
 *
 * <p>Must only be called on a request thread. {@code SecurityContextHolder} is thread-local, so the
 * Spring Batch executor sees an empty context — the bulk import therefore captures the owner here,
 * in the request thread, and carries it as a job parameter.
 */
@Component
public class CurrentUserProvider {

    private static final String ROLE_ADMIN = "ROLE_ADMIN";

    /**
     * @throws IllegalStateException if there is no authenticated, non-anonymous caller. Every caller
     *         sits behind {@code authenticated()} in the filter chain, so this is a wiring bug
     *         rather than an authorization outcome.
     */
    public CurrentUser require() {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication == null
                || !authentication.isAuthenticated()
                || authentication instanceof AnonymousAuthenticationToken) {
            throw new IllegalStateException("No authenticated user in the security context");
        }

        boolean admin = authentication.getAuthorities().stream()
                .map(GrantedAuthority::getAuthority)
                .anyMatch(ROLE_ADMIN::equals);

        return new CurrentUser(authentication.getName(), admin);
    }
}
```

- [ ] **Step 4: Run the test to verify it passes**

Run: `.\mvnw -q test -Dtest=CurrentUserProviderTest`
Expected: PASS, 6 tests.

- [ ] **Step 5: Commit**

```bash
git add src/main/java/com/hhh/url/shorter_url/security/CurrentUser.java src/main/java/com/hhh/url/shorter_url/security/CurrentUserProvider.java src/test/java/com/hhh/url/shorter_url/security/CurrentUserProviderTest.java
git commit -m "feat(auth): resolve the authenticated caller into a CurrentUser value object"
```

---

## Task 3: `OwnerRef` and `UrlAccessPolicy`

**Files:**
- Create: `src/main/java/com/hhh/url/shorter_url/dto/projection/OwnerRef.java`
- Create: `src/main/java/com/hhh/url/shorter_url/security/UrlAccessPolicy.java`
- Test: `src/test/java/com/hhh/url/shorter_url/security/UrlAccessPolicyTest.java`

**Interfaces:**
- Consumes: `CurrentUser` (Task 2), `ResourceNotFoundException` and `ForbiddenException` (Phase 1 Task 5).
- Produces:
  - `record OwnerRef(long id, String ownerSub)` with `boolean isShared()`.
  - `@Component UrlAccessPolicy` with `boolean canRead(CurrentUser, OwnerRef)`, `boolean canWrite(CurrentUser, OwnerRef)`, `void assertCanRead(CurrentUser, OwnerRef)`, `void assertCanWrite(CurrentUser, OwnerRef)`.

  Phase 3 calls `assertCanRead` in `getById` and `assertCanWrite` in `update`/`delete`. Phase 4 calls `assertCanRead` for batch status. **These exact names and parameter orders are relied on** — `(CurrentUser, OwnerRef)`, never the reverse.

**The rule being encoded** (from the spec):

| Row | Non-admin read | Non-admin write | Admin |
|---|---|---|---|
| `owner_sub = user.sub` | allow | allow | allow |
| `owner_sub IS NULL` (shared) | allow | **403** | allow |
| `owner_sub` = another sub | **404** | **404** | allow |

`assertCanWrite` checks readability **first**, so an unreadable row yields 404 rather than 403 — otherwise a 403 would confirm that another user's id exists.

- [ ] **Step 1: Write the failing test**

File: `src/test/java/com/hhh/url/shorter_url/security/UrlAccessPolicyTest.java`

```java
package com.hhh.url.shorter_url.security;

import com.hhh.url.shorter_url.dto.projection.OwnerRef;
import com.hhh.url.shorter_url.exception.ForbiddenException;
import com.hhh.url.shorter_url.exception.ResourceNotFoundException;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class UrlAccessPolicyTest {

    private static final CurrentUser USER = new CurrentUser("sub-me", false);
    private static final CurrentUser ADMIN = new CurrentUser("sub-admin", true);

    private static final OwnerRef MINE = new OwnerRef(1L, "sub-me");
    private static final OwnerRef SHARED = new OwnerRef(2L, null);
    private static final OwnerRef SOMEONE_ELSES = new OwnerRef(3L, "sub-other");

    private final UrlAccessPolicy policy = new UrlAccessPolicy();

    @Test
    void ownerRefKnowsWhenItIsShared() {
        assertTrue(SHARED.isShared());
        assertFalse(MINE.isShared());
    }

    @Nested
    class Read {

        @Test
        void userCanReadOwnRow() {
            assertTrue(policy.canRead(USER, MINE));
        }

        @Test
        void userCanReadSharedRow() {
            assertTrue(policy.canRead(USER, SHARED));
        }

        @Test
        void userCannotReadAnotherUsersRow() {
            assertFalse(policy.canRead(USER, SOMEONE_ELSES));
        }

        @Test
        void adminCanReadEverything() {
            assertTrue(policy.canRead(ADMIN, MINE));
            assertTrue(policy.canRead(ADMIN, SHARED));
            assertTrue(policy.canRead(ADMIN, SOMEONE_ELSES));
        }
    }

    @Nested
    class Write {

        @Test
        void userCanWriteOwnRow() {
            assertTrue(policy.canWrite(USER, MINE));
        }

        @Test
        void userCannotWriteSharedRow() {
            assertFalse(policy.canWrite(USER, SHARED));
        }

        @Test
        void userCannotWriteAnotherUsersRow() {
            assertFalse(policy.canWrite(USER, SOMEONE_ELSES));
        }

        @Test
        void adminCanWriteEverythingIncludingSharedRows() {
            assertTrue(policy.canWrite(ADMIN, MINE));
            assertTrue(policy.canWrite(ADMIN, SHARED));
            assertTrue(policy.canWrite(ADMIN, SOMEONE_ELSES));
        }
    }

    // Named "Throwing" rather than "Assertions" so the nested class cannot shadow
    // org.junit.jupiter.api.Assertions for a future reader who adds a qualified call.
    @Nested
    class Throwing {

        @Test
        void assertCanReadPassesForOwnAndSharedRows() {
            assertDoesNotThrow(() -> policy.assertCanRead(USER, MINE));
            assertDoesNotThrow(() -> policy.assertCanRead(USER, SHARED));
        }

        @Test
        void assertCanReadRaises404ForAnotherUsersRow() {
            assertThrows(ResourceNotFoundException.class,
                    () -> policy.assertCanRead(USER, SOMEONE_ELSES));
        }

        @Test
        void assertCanWritePassesForOwnRow() {
            assertDoesNotThrow(() -> policy.assertCanWrite(USER, MINE));
        }

        @Test
        void assertCanWriteRaises403ForASharedRow() {
            assertThrows(ForbiddenException.class, () -> policy.assertCanWrite(USER, SHARED));
        }

        @Test
        void assertCanWriteRaises404NotForbiddenForAnotherUsersRow() {
            // 404, never 403 — a 403 here would confirm the id exists.
            assertThrows(ResourceNotFoundException.class,
                    () -> policy.assertCanWrite(USER, SOMEONE_ELSES));
        }

        @Test
        void assertionsNeverThrowForAnAdmin() {
            assertDoesNotThrow(() -> policy.assertCanRead(ADMIN, SOMEONE_ELSES));
            assertDoesNotThrow(() -> policy.assertCanWrite(ADMIN, SOMEONE_ELSES));
            assertDoesNotThrow(() -> policy.assertCanWrite(ADMIN, SHARED));
        }

        @Test
        void notFoundMessageCarriesTheRequestedId() {
            ResourceNotFoundException thrown = assertThrows(ResourceNotFoundException.class,
                    () -> policy.assertCanRead(USER, SOMEONE_ELSES));

            assertTrue(thrown.getMessage().contains("3"));
        }
    }
}
```

- [ ] **Step 2: Run the test to verify it fails**

Run: `.\mvnw -q test -Dtest=UrlAccessPolicyTest`
Expected: compilation failure — `cannot find symbol: class OwnerRef`.

- [ ] **Step 3: Write the implementations**

File: `src/main/java/com/hhh/url/shorter_url/dto/projection/OwnerRef.java`

```java
package com.hhh.url.shorter_url.dto.projection;

/**
 * Just enough of a {@code urls} row to make an authorization decision.
 *
 * <p>Loaded by a JPQL constructor expression so the authorization check costs one narrow query
 * instead of fetching (and caching) the whole entity before the caller is known to be allowed to
 * see it.
 *
 * @param id       row id, used to build the not-found message
 * @param ownerSub owning Cognito {@code sub}, or {@code null} when the row is shared
 */
public record OwnerRef(long id, String ownerSub) {

    public boolean isShared() {
        return ownerSub == null;
    }
}
```

File: `src/main/java/com/hhh/url/shorter_url/security/UrlAccessPolicy.java`

```java
package com.hhh.url.shorter_url.security;

import com.hhh.url.shorter_url.dto.projection.OwnerRef;
import com.hhh.url.shorter_url.exception.ForbiddenException;
import com.hhh.url.shorter_url.exception.ResourceNotFoundException;
import org.springframework.stereotype.Component;

/**
 * The single definition of who may read and write a URL.
 *
 * <table>
 *   <caption>Access rules</caption>
 *   <tr><th>Row</th><th>Non-admin read</th><th>Non-admin write</th><th>Admin</th></tr>
 *   <tr><td>owned by caller</td><td>allow</td><td>allow</td><td>allow</td></tr>
 *   <tr><td>shared (null owner)</td><td>allow</td><td>403</td><td>allow</td></tr>
 *   <tr><td>owned by someone else</td><td>404</td><td>404</td><td>allow</td></tr>
 * </table>
 *
 * <p>Pure logic — no repository, no security context. The caller supplies both operands.
 */
@Component
public class UrlAccessPolicy {

    public boolean canRead(CurrentUser user, OwnerRef owner) {
        return user.admin()
                || owner.isShared()
                || user.sub().equals(owner.ownerSub());
    }

    public boolean canWrite(CurrentUser user, OwnerRef owner) {
        return user.admin()
                || (!owner.isShared() && user.sub().equals(owner.ownerSub()));
    }

    public void assertCanRead(CurrentUser user, OwnerRef owner) {
        if (!canRead(user, owner)) {
            throw new ResourceNotFoundException("Url not found with id: " + owner.id());
        }
    }

    /**
     * Readability is checked first on purpose: a row the caller may not see must answer 404, because
     * a 403 would confirm that the id exists.
     */
    public void assertCanWrite(CurrentUser user, OwnerRef owner) {
        assertCanRead(user, owner);
        if (!canWrite(user, owner)) {
            throw new ForbiddenException("Shared URLs can only be modified by an administrator");
        }
    }
}
```

- [ ] **Step 4: Run the test to verify it passes**

Run: `.\mvnw -q test -Dtest=UrlAccessPolicyTest`
Expected: PASS, 15 tests (1 top-level + 4 `Read` + 4 `Write` + 6 `Throwing`).

- [ ] **Step 5: Commit**

```bash
git add src/main/java/com/hhh/url/shorter_url/dto/projection/OwnerRef.java src/main/java/com/hhh/url/shorter_url/security/UrlAccessPolicy.java src/test/java/com/hhh/url/shorter_url/security/UrlAccessPolicyTest.java
git commit -m "feat(auth): add UrlAccessPolicy encoding the read/write ownership rules"
```

---

## Task 4: Phase gate

- [ ] **Step 1: Run the full suite**

Run: `.\mvnw -q test`
Expected: PASS. Phase 1's tests plus 21 new tests from Tasks 2 and 3.

- [ ] **Step 2: Confirm no behaviour changed**

```powershell
.\mvnw spring-boot:run
```

Then, with an access token for `admin` (see the index file for how to mint one):

```powershell
curl.exe -i -H "Authorization: Bearer $token" http://localhost:8080/api/v1/urls
```

Expected: `200` listing **all** URLs, including seeded ones. Ownership is not enforced yet — `UrlAccessPolicy` exists but nothing calls it. If this returns a filtered list, something was wired early; back it out and keep Phase 2 inert.

- [ ] **Step 3: Confirm the new column is populated by nothing yet**

```powershell
docker exec -it postgres_db psql -U postgres -d shorten_url -c "SELECT count(*) FROM urls WHERE owner_sub IS NOT NULL;"
```

Expected: `0`. `create()` does not stamp owners until Phase 3.

- [ ] **Step 4: Proceed**

Continue to [Phase 3](2026-07-28-cognito-auth-phase-3-url-enforcement.md).

---

## Phase 2 exit criteria

- [ ] `.\mvnw test` passes.
- [ ] `V5` applied; `owner_sub` and both indexes exist on `urls` and `url_file_batches`.
- [ ] Application starts with `ddl-auto: validate`, proving the entity mappings match the columns.
- [ ] `UrlAccessPolicy` covers all nine rule cells plus the 404-before-403 ordering, under test.
- [ ] `CurrentUserProvider` rejects both an empty context and an anonymous token.
- [ ] API behaviour is unchanged from Phase 1.
