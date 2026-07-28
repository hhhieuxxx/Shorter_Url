# Phase 3 — URL Service Enforcement

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Index:** [2026-07-28-cognito-auth-plan.md](2026-07-28-cognito-auth-plan.md) — **read its Global Constraints before starting.**
**Prerequisite:** Phase 2 complete and its exit criteria met.

**Goal:** Wire ownership into `UrlServiceImpl` — stamp owners on create, scope reads, authorize outside the `url_details` cache, and assert write permission on update and delete.

**Architecture:** Reads never load rows the caller may not see: the list query is owner-scoped in JPQL, and single-row access is decided from a narrow `OwnerRef` projection *before* the full entity is fetched or cached. The `@Cacheable` fetch moves to a separate `UrlDetailsReader` bean so the authorization check cannot be short-circuited by a warm cache entry.

**Behaviour changes visible to clients after this phase:**
1. `GET /api/v1/urls` returns only the caller's own rows plus shared rows (admins still see everything).
2. `PUT`/`DELETE` on a shared row returns **403**; on another user's row, **404**.
3. `POST /api/v1/urls` no longer reuses another user's row for the same target URL — each user gets their own short code.

---

## File Structure

| File | Responsibility |
|---|---|
| `repository/UrlRepository.java` (modify) | Owner projection, owner-scoped list, owner-scoped de-dup |
| `dto/response/UrlResponse.java` (modify) | Expose `ownerSub` |
| `mapper/UrlMapper.java` (modify) | Never let an update null out `ownerSub` |
| `service/UrlDetailsReader.java` (create) | The `@Cacheable` detail fetch, called only after authorization |
| `model/Url.java` (modify) | `createNew` takes `ownerSub` |
| `service/impl/UrlServiceImpl.java` (modify) | Owner stamping, scoped reads, write assertions |

---

## Task 1: Repository queries

**Files:**
- Modify: `src/main/java/com/hhh/url/shorter_url/repository/UrlRepository.java`

**Interfaces:**
- Consumes: `OwnerRef` (Phase 2 Task 3).
- Produces, all relied on by later tasks and by Phase 4:
  - `Optional<OwnerRef> findOwnerRefById(long id)`
  - `Page<Url> findVisibleTo(String ownerSub, Pageable pageable)`
  - `Optional<Url> findByOriginalUrlAndCustomAliasIsNullAndOwnerSub(String originalUrl, String ownerSub)`
  - `List<Url> findByOriginalUrlInAndCustomAliasIsNullAndOwnerSub(Collection<String> originalUrls, String ownerSub)`

No unit test: these are Spring Data declarations with no logic of our own. Their correctness is verified by application startup — Hibernate parses every `@Query` at bootstrap and derived method names are validated against the entity, so a typo fails the boot rather than a request.

**The one syntax trap:** a JPQL constructor expression needs the **fully-qualified** class name. `select new OwnerRef(...)` fails; `select new com.hhh.url.shorter_url.dto.projection.OwnerRef(...)` works.

- [ ] **Step 1: Add the four methods**

Add these to `UrlRepository`, keeping the existing methods untouched. Note the new imports: `org.springframework.data.domain.Page`, `org.springframework.data.domain.Pageable`, `org.springframework.data.jpa.repository.Query`, `org.springframework.data.repository.query.Param`, and `com.hhh.url.shorter_url.dto.projection.OwnerRef`.

```java
    /**
     * Narrow projection used to authorize access before the full row is fetched or cached.
     * Empty result → 404. Present with a {@code null} ownerSub → the row is shared.
     */
    @Query("select new com.hhh.url.shorter_url.dto.projection.OwnerRef(u.id, u.ownerSub) "
            + "from Url u where u.id = :id")
    Optional<OwnerRef> findOwnerRefById(@Param("id") long id);

    /** Rows a non-admin caller may read: their own, plus shared rows. */
    @Query("select u from Url u where u.ownerSub = :ownerSub or u.ownerSub is null")
    Page<Url> findVisibleTo(@Param("ownerSub") String ownerSub, Pageable pageable);

    /** Case A de-dup, scoped to the caller — never reuses another user's or a shared row. */
    Optional<Url> findByOriginalUrlAndCustomAliasIsNullAndOwnerSub(String originalUrl, String ownerSub);

    /** Batch Case A de-dup, scoped to the importer. */
    List<Url> findByOriginalUrlInAndCustomAliasIsNullAndOwnerSub(Collection<String> originalUrls,
                                                                String ownerSub);
```

- [ ] **Step 2: Verify by starting the application**

```powershell
docker-compose up -d
.\mvnw spring-boot:run
```

Expected: clean startup. A malformed constructor expression aborts with
`org.hibernate.query.SemanticException: Could not resolve class named 'OwnerRef'`, and a bad derived
name aborts with `Could not create query for public abstract ... No property 'ownerSub' found`.

Stop the app.

- [ ] **Step 3: Commit**

```bash
git add src/main/java/com/hhh/url/shorter_url/repository/UrlRepository.java
git commit -m "feat(auth): add owner projection and owner-scoped url queries"
```

---

## Task 2: Expose `ownerSub` on the response, protect it in the mapper

**Files:**
- Modify: `src/main/java/com/hhh/url/shorter_url/dto/response/UrlResponse.java`
- Modify: `src/main/java/com/hhh/url/shorter_url/mapper/UrlMapper.java`
- Test: `src/test/java/com/hhh/url/shorter_url/mapper/UrlMapperTest.java`

**Interfaces:**
- Consumes: `Url.ownerSub` (Phase 2 Task 1).
- Produces: `UrlResponse.getOwnerSub()` / `setOwnerSub(String)` and `UrlResponse.builder().ownerSub(...)` via the existing Lombok `@Data`/`@Builder`.

**Why the mapper needs an explicit ignore:** `updateEntityFromRequest` maps `UrlRequest` onto an existing `Url`. `UrlRequest` has no `ownerSub`, so MapStruct leaves it alone today — but that is a consequence of the default unmapped-target policy, not a stated intent. An explicit `@Mapping(target = "ownerSub", ignore = true)` makes it impossible for a later field addition to silently reassign ownership on update.

- [ ] **Step 1: Write the failing test**

File: `src/test/java/com/hhh/url/shorter_url/mapper/UrlMapperTest.java`

```java
package com.hhh.url.shorter_url.mapper;

import com.hhh.url.shorter_url.dto.request.UrlRequest;
import com.hhh.url.shorter_url.dto.response.UrlResponse;
import com.hhh.url.shorter_url.model.Url;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

class UrlMapperTest {

    // MapStruct generates UrlMapperImpl into the same package at compile time.
    private final UrlMapper mapper = new UrlMapperImpl();

    @Test
    void toResponseCopiesOwnerSub() {
        Url entity = new Url();
        entity.setOriginalUrl("https://example.com");
        entity.setOwnerSub("sub-42");

        UrlResponse response = mapper.toResponse(entity);

        assertEquals("sub-42", response.getOwnerSub());
    }

    @Test
    void toResponseLeavesOwnerSubNullForASharedRow() {
        Url entity = new Url();
        entity.setOriginalUrl("https://example.com");

        assertNull(mapper.toResponse(entity).getOwnerSub());
    }

    @Test
    void updateEntityFromRequestNeverClearsOwnerSub() {
        Url entity = new Url();
        entity.setOriginalUrl("https://old.example.com");
        entity.setOwnerSub("sub-42");

        UrlRequest request = new UrlRequest();
        request.setOriginalUrl("https://new.example.com");

        mapper.updateEntityFromRequest(request, entity);

        assertEquals("https://new.example.com", entity.getOriginalUrl());
        assertEquals("sub-42", entity.getOwnerSub());
    }
}
```

- [ ] **Step 2: Run the test to verify it fails**

Run: `.\mvnw -q test -Dtest=UrlMapperTest`
Expected: compilation failure — `cannot find symbol: method getOwnerSub()` on `UrlResponse`.

- [ ] **Step 3: Add the field and the mapping rule**

In `dto/response/UrlResponse.java`, add after `tags`:

```java
    /** Owning Cognito {@code sub}; {@code null} means the URL is shared and read-only for non-admins. */
    private String ownerSub;
```

In `mapper/UrlMapper.java`, add one more `@Mapping` to `updateEntityFromRequest`, alongside the existing ignores:

```java
    @Mapping(target = "ownerSub", ignore = true)
```

- [ ] **Step 4: Run the test to verify it passes**

Run: `.\mvnw -q test -Dtest=UrlMapperTest`
Expected: PASS, 3 tests.

- [ ] **Step 5: Commit**

```bash
git add src/main/java/com/hhh/url/shorter_url/dto/response/UrlResponse.java src/main/java/com/hhh/url/shorter_url/mapper/UrlMapper.java src/test/java/com/hhh/url/shorter_url/mapper/UrlMapperTest.java
git commit -m "feat(auth): expose ownerSub on UrlResponse and pin it against update mapping"
```

---

## Task 3: Split `getById` — authorize outside the cache

**Files:**
- Create: `src/main/java/com/hhh/url/shorter_url/service/UrlDetailsReader.java`
- Modify: `src/main/java/com/hhh/url/shorter_url/service/impl/UrlServiceImpl.java`
- Modify: `src/test/java/com/hhh/url/shorter_url/service/impl/UrlServiceImplTest.java`
- Test: `src/test/java/com/hhh/url/shorter_url/service/impl/UrlServiceImplOwnershipTest.java`

**Interfaces:**
- Consumes: `UrlRepository.findOwnerRefById` (Task 1), `CurrentUserProvider.require()` and `UrlAccessPolicy.assertCanRead` (Phase 2).
- Produces: `@Component UrlDetailsReader` with `UrlResponse findById(long id)`; `UrlServiceImpl` gains three constructor dependencies — `CurrentUserProvider`, `UrlAccessPolicy`, `UrlDetailsReader` — and a private `OwnerRef requireOwnerRef(long id)` helper reused by Tasks 4–6.

**The bug this task exists to prevent:** `getById` is currently `@Cacheable("url_details", key = "#id")` with the ownership check *inside* the method. User A reads their URL, the response is cached under the id, then user B requests the same id, hits the cache, and receives the row with **no check having run**. Moving the `@Cacheable` method to a separate bean keeps the cache shared and effective while guaranteeing the decision always executes.

It must be a **separate bean**, not a private method in the same class: an internal `this.findById(id)` call does not pass through the Spring proxy, so the annotation would be silently inert.

- [ ] **Step 1: Write the failing test**

File: `src/test/java/com/hhh/url/shorter_url/service/impl/UrlServiceImplOwnershipTest.java`

```java
package com.hhh.url.shorter_url.service.impl;

import com.hhh.url.shorter_url.dto.projection.OwnerRef;
import com.hhh.url.shorter_url.dto.response.UrlResponse;
import com.hhh.url.shorter_url.exception.ResourceNotFoundException;
import com.hhh.url.shorter_url.mapper.UrlMapper;
import com.hhh.url.shorter_url.repository.UrlRepository;
import com.hhh.url.shorter_url.security.CurrentUser;
import com.hhh.url.shorter_url.security.CurrentUserProvider;
import com.hhh.url.shorter_url.security.UrlAccessPolicy;
import com.hhh.url.shorter_url.service.Base62Service;
import com.hhh.url.shorter_url.service.UrlDetailsReader;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.Spy;
import org.mockito.InjectMocks;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.redis.core.RedisTemplate;

import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class UrlServiceImplOwnershipTest {

    @Mock
    private UrlRepository urlRepository;

    @Mock
    private UrlMapper urlMapper;

    @Mock
    private Base62Service base62Service;

    @Mock
    private RedisTemplate<String, Object> redisTemplate;

    @Mock
    private CurrentUserProvider currentUserProvider;

    @Mock
    private UrlDetailsReader urlDetailsReader;

    // Real policy: the point of these tests is that the service consults it correctly,
    // and the rules themselves are already covered by UrlAccessPolicyTest.
    @Spy
    private UrlAccessPolicy urlAccessPolicy = new UrlAccessPolicy();

    @InjectMocks
    private UrlServiceImpl urlService;

    @Test
    void getById_ownRow_delegatesToTheCachedReader() {
        UrlResponse expected = UrlResponse.builder().id(7L).ownerSub("sub-me").build();
        when(currentUserProvider.require()).thenReturn(new CurrentUser("sub-me", false));
        when(urlRepository.findOwnerRefById(7L)).thenReturn(Optional.of(new OwnerRef(7L, "sub-me")));
        when(urlDetailsReader.findById(7L)).thenReturn(expected);

        assertEquals(expected, urlService.getById(7L));
    }

    @Test
    void getById_sharedRow_isReadable() {
        UrlResponse expected = UrlResponse.builder().id(8L).build();
        when(currentUserProvider.require()).thenReturn(new CurrentUser("sub-me", false));
        when(urlRepository.findOwnerRefById(8L)).thenReturn(Optional.of(new OwnerRef(8L, null)));
        when(urlDetailsReader.findById(8L)).thenReturn(expected);

        assertEquals(expected, urlService.getById(8L));
    }

    @Test
    void getById_anotherUsersRow_throwsNotFoundAndNeverTouchesTheCachedReader() {
        when(currentUserProvider.require()).thenReturn(new CurrentUser("sub-me", false));
        when(urlRepository.findOwnerRefById(9L)).thenReturn(Optional.of(new OwnerRef(9L, "sub-other")));

        assertThrows(ResourceNotFoundException.class, () -> urlService.getById(9L));

        // The critical assertion: authorization runs BEFORE the cached fetch, so a warm
        // url_details entry cannot leak another user's row.
        verify(urlDetailsReader, never()).findById(9L);
    }

    @Test
    void getById_missingRow_throwsNotFound() {
        when(currentUserProvider.require()).thenReturn(new CurrentUser("sub-me", false));
        when(urlRepository.findOwnerRefById(404L)).thenReturn(Optional.empty());

        assertThrows(ResourceNotFoundException.class, () -> urlService.getById(404L));
    }

    @Test
    void getById_adminReadsAnotherUsersRow() {
        UrlResponse expected = UrlResponse.builder().id(9L).ownerSub("sub-other").build();
        when(currentUserProvider.require()).thenReturn(new CurrentUser("sub-admin", true));
        when(urlRepository.findOwnerRefById(9L)).thenReturn(Optional.of(new OwnerRef(9L, "sub-other")));
        when(urlDetailsReader.findById(9L)).thenReturn(expected);

        assertEquals(expected, urlService.getById(9L));
    }
}
```

- [ ] **Step 2: Run the test to verify it fails**

Run: `.\mvnw -q test -Dtest=UrlServiceImplOwnershipTest`
Expected: compilation failure — `cannot find symbol: class UrlDetailsReader`.

- [ ] **Step 3: Create `UrlDetailsReader`**

File: `src/main/java/com/hhh/url/shorter_url/service/UrlDetailsReader.java`

```java
package com.hhh.url.shorter_url.service;

import com.hhh.url.shorter_url.dto.response.UrlResponse;
import com.hhh.url.shorter_url.exception.ResourceNotFoundException;
import com.hhh.url.shorter_url.mapper.UrlMapper;
import com.hhh.url.shorter_url.model.Url;
import com.hhh.url.shorter_url.repository.UrlRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.cache.annotation.Cacheable;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/**
 * The cached read of a single URL's detail payload.
 *
 * <p>Lives in its own bean so that {@code UrlServiceImpl.getById} can authorize the caller
 * <em>before</em> this method runs. If the {@code @Cacheable} fetch and the ownership check shared a
 * method, a cache hit would return the row without the check executing — one user's warm entry would
 * serve another user's request.
 *
 * <p>A separate bean rather than a private method: an internal {@code this.findById(id)} call does
 * not pass through the Spring proxy, which would make {@code @Cacheable} silently inert.
 */
@Component
@RequiredArgsConstructor
public class UrlDetailsReader {

    private final UrlRepository urlRepository;
    private final UrlMapper urlMapper;

    @Transactional(readOnly = true)
    @Cacheable(value = "url_details", key = "#id")
    public UrlResponse findById(long id) {
        Url entity = urlRepository.findById(id)
                .orElseThrow(() -> new ResourceNotFoundException("Url not found with id: " + id));
        return urlMapper.toResponse(entity);
    }
}
```

- [ ] **Step 4: Rewire `UrlServiceImpl.getById`**

Add three fields to the `@RequiredArgsConstructor` dependency block, after `redisTemplate`:

```java
    private final CurrentUserProvider currentUserProvider;
    private final UrlAccessPolicy urlAccessPolicy;
    private final UrlDetailsReader urlDetailsReader;
```

New imports: `com.hhh.url.shorter_url.dto.projection.OwnerRef`, `com.hhh.url.shorter_url.security.CurrentUser`, `com.hhh.url.shorter_url.security.CurrentUserProvider`, `com.hhh.url.shorter_url.security.UrlAccessPolicy`, `com.hhh.url.shorter_url.service.UrlDetailsReader`.

Replace the whole `getById` method — **removing** its `@Cacheable` and `@Transactional` annotations, which now live on `UrlDetailsReader.findById`:

```java
    @Override
    public UrlResponse getById(long id) {
        urlAccessPolicy.assertCanRead(currentUserProvider.require(), requireOwnerRef(id));
        return urlDetailsReader.findById(id);
    }
```

Add this private helper at the bottom of the class, next to `computeTtl`:

```java
    /**
     * Loads only the owner of a row so access can be decided before the entity is fetched.
     * A missing row is a 404 regardless of who is asking.
     */
    private OwnerRef requireOwnerRef(long id) {
        return urlRepository.findOwnerRefById(id)
                .orElseThrow(() -> new ResourceNotFoundException("Url not found with id: " + id));
    }
```

- [ ] **Step 5: Keep the existing test compiling**

`UrlServiceImplTest` uses `@InjectMocks`, which picks the largest constructor and passes `null` for any dependency it has no mock for. Add these three fields alongside the existing `@Mock` declarations so the new dependencies are injected rather than null:

```java
    @Mock
    private CurrentUserProvider currentUserProvider;

    @Mock
    private UrlAccessPolicy urlAccessPolicy;

    @Mock
    private UrlDetailsReader urlDetailsReader;
```

Add the matching imports. Do **not** add stubs yet — the existing tests only exercise `create()`, which does not consult these dependencies until Task 5.

- [ ] **Step 6: Run both service test classes**

Run: `.\mvnw -q test -Dtest=UrlServiceImplOwnershipTest+UrlServiceImplTest`
Expected: PASS. 5 new tests, plus the existing create-path tests still green.

- [ ] **Step 7: Commit**

```bash
git add src/main/java/com/hhh/url/shorter_url/service/UrlDetailsReader.java src/main/java/com/hhh/url/shorter_url/service/impl/UrlServiceImpl.java src/test/java/com/hhh/url/shorter_url/service/impl/UrlServiceImplOwnershipTest.java src/test/java/com/hhh/url/shorter_url/service/impl/UrlServiceImplTest.java
git commit -m "fix(auth): authorize getById outside the url_details cache"
```

---

## Task 4: Scope the list endpoint

**Files:**
- Modify: `src/main/java/com/hhh/url/shorter_url/service/impl/UrlServiceImpl.java`
- Modify: `src/test/java/com/hhh/url/shorter_url/service/impl/UrlServiceImplOwnershipTest.java`

**Interfaces:**
- Consumes: `UrlRepository.findVisibleTo` (Task 1), `CurrentUserProvider.require()`.
- Produces: no new API.

- [ ] **Step 1: Write the failing tests**

Append to `UrlServiceImplOwnershipTest`. Add imports `org.springframework.data.domain.Page`, `org.springframework.data.domain.PageImpl`, `org.springframework.data.domain.PageRequest`, `org.springframework.data.domain.Pageable`, `com.hhh.url.shorter_url.model.Url`, and `java.util.List`.

```java
    @Test
    void getAll_nonAdmin_isScopedToOwnAndSharedRows() {
        Pageable pageable = PageRequest.of(0, 20);
        Url row = new Url();
        row.setOwnerSub("sub-me");
        when(currentUserProvider.require()).thenReturn(new CurrentUser("sub-me", false));
        when(urlRepository.findVisibleTo("sub-me", pageable)).thenReturn(new PageImpl<>(List.of(row)));
        when(urlMapper.toResponse(row)).thenReturn(UrlResponse.builder().ownerSub("sub-me").build());

        Page<UrlResponse> result = urlService.getAll(pageable);

        assertEquals(1, result.getTotalElements());
        verify(urlRepository, never()).findAll(pageable);
    }

    @Test
    void getAll_admin_seesEverything() {
        Pageable pageable = PageRequest.of(0, 20);
        Url row = new Url();
        row.setOwnerSub("sub-other");
        when(currentUserProvider.require()).thenReturn(new CurrentUser("sub-admin", true));
        when(urlRepository.findAll(pageable)).thenReturn(new PageImpl<>(List.of(row)));
        when(urlMapper.toResponse(row)).thenReturn(UrlResponse.builder().ownerSub("sub-other").build());

        Page<UrlResponse> result = urlService.getAll(pageable);

        assertEquals(1, result.getTotalElements());
        verify(urlRepository, never()).findVisibleTo("sub-admin", pageable);
    }
```

- [ ] **Step 2: Run the tests to verify they fail**

Run: `.\mvnw -q test -Dtest=UrlServiceImplOwnershipTest`
Expected: `getAll_nonAdmin_isScopedToOwnAndSharedRows` fails — Mockito reports the unnecessary `findVisibleTo` stub, because `getAll` still calls `findAll`.

- [ ] **Step 3: Rewrite `getAll`**

```java
    @Override
    @Transactional(readOnly = true)
    public Page<UrlResponse> getAll(Pageable pageable) {
        CurrentUser user = currentUserProvider.require();
        Page<Url> page = user.admin()
                ? urlRepository.findAll(pageable)
                : urlRepository.findVisibleTo(user.sub(), pageable);
        return page.map(urlMapper::toResponse);
    }
```

- [ ] **Step 4: Run the tests to verify they pass**

Run: `.\mvnw -q test -Dtest=UrlServiceImplOwnershipTest`
Expected: PASS, 7 tests.

- [ ] **Step 5: Commit**

```bash
git add src/main/java/com/hhh/url/shorter_url/service/impl/UrlServiceImpl.java src/test/java/com/hhh/url/shorter_url/service/impl/UrlServiceImplOwnershipTest.java
git commit -m "feat(auth): scope url listing to the caller's own and shared rows"
```

---

## Task 5: Stamp the owner on create, scope de-dup

**Files:**
- Modify: `src/main/java/com/hhh/url/shorter_url/model/Url.java`
- Modify: `src/main/java/com/hhh/url/shorter_url/service/impl/UrlServiceImpl.java`
- Modify: `src/test/java/com/hhh/url/shorter_url/service/impl/UrlServiceImplTest.java`

**Interfaces:**
- Consumes: `UrlRepository.findByOriginalUrlAndCustomAliasIsNullAndOwnerSub` (Task 1).
- Produces: `Url.createNew(String originalUrl, String domain, String description, String tags, String customAlias, String ownerSub)` — the `ownerSub` parameter is **appended last**. Phase 4's writer does not use `createNew` (it uses `new Url()` plus setters), so this signature change has exactly two call sites, both inside `create()`.

**Two behaviour changes, both intentional:**
1. **Per-owner de-dup.** Previously a second user shortening an already-shortened URL was handed the *first* user's row — which then did not appear in the second user's list. De-dup now matches only rows the caller owns; shared rows are never reused.
2. **Cross-owner alias conflict.** `short_code` is a global namespace, so the alias lookup stays global, but reuse now also requires the existing row to belong to the caller. An alias held by another user (or by a shared row) is a `BadRequestException`, not a reuse.

- [ ] **Step 1: Update the existing test's fixtures to express ownership**

In `UrlServiceImplTest`, change the `urlEntity` helper to take an owner, and add a `@BeforeEach` that stubs the caller. Every existing test in this class exercises `create()`, so the stub is always used and strict-stubs will not complain.

```java
    private static final String OWNER_SUB = "sub-me";

    @BeforeEach
    void authenticateCaller() {
        when(currentUserProvider.require()).thenReturn(new CurrentUser(OWNER_SUB, false));
    }

    private static Url urlEntity(String originalUrl, String customAlias, String shortCode,
                                 LocalDateTime expiredAt) {
        Url url = new Url();
        url.setOriginalUrl(originalUrl);
        url.setDomain(URL_LOCAL);
        url.setCustomAlias(customAlias);
        url.setShortCode(shortCode);
        url.setExpiredAt(expiredAt);
        url.setOwnerSub(OWNER_SUB);
        return url;
    }
```

Add imports `com.hhh.url.shorter_url.security.CurrentUser` and, if the class does not already have it, `org.junit.jupiter.api.BeforeEach`.

If the class already declares a `@BeforeEach` method, merge the `when(...)` line into it rather than adding a second one.

Then, in the `WhenNoCustomAlias` nested class, replace every stub of the old de-dup lookup:

```java
    // before
    when(urlRepository.findByOriginalUrlAndCustomAliasIsNull(anyString())).thenReturn(...);
    // after
    when(urlRepository.findByOriginalUrlAndCustomAliasIsNullAndOwnerSub(anyString(), eq(OWNER_SUB)))
            .thenReturn(...);
```

- [ ] **Step 2: Add the two new ownership tests**

Append inside the `WhenCustomAliasProvided` nested class of `UrlServiceImplTest`:

```java
        @Test
        void create_aliasHeldByAnotherUser_sameOriginalUrl_throwsBadRequest() {
            Url theirs = urlEntity("https://example.com", "promo", "promo", null);
            theirs.setOwnerSub("sub-other");
            when(urlRepository.findByCustomAlias("promo")).thenReturn(Optional.of(theirs));

            // Short codes are global: the alias is taken, so this is a conflict rather than a reuse.
            assertThrows(BadRequestException.class,
                    () -> urlService.create(request("https://example.com", "promo")));
        }

        @Test
        void create_aliasHeldBySharedRow_throwsBadRequest() {
            Url shared = urlEntity("https://example.com", "promo", "promo", null);
            shared.setOwnerSub(null);
            when(urlRepository.findByCustomAlias("promo")).thenReturn(Optional.of(shared));

            assertThrows(BadRequestException.class,
                    () -> urlService.create(request("https://example.com", "promo")));
        }
```

Append inside the `WhenNoCustomAlias` nested class:

```java
        @Test
        void create_noAlias_stampsTheCallerAsOwner() {
            when(urlRepository.findByOriginalUrlAndCustomAliasIsNullAndOwnerSub(
                    "https://example.com", OWNER_SUB)).thenReturn(Optional.empty());
            when(redisTemplate.opsForValue()).thenReturn(valueOperations);
            when(base62Service.generateShortCode(anyLong())).thenReturn("abc123");

            urlService.create(request("https://example.com", null));

            ArgumentCaptor<Url> captor = ArgumentCaptor.forClass(Url.class);
            verify(urlRepository, atLeastOnce()).save(captor.capture());
            assertEquals(OWNER_SUB, captor.getValue().getOwnerSub());
        }
```

Ensure `org.mockito.Mockito.atLeastOnce` is among the static imports (`import static org.mockito.Mockito.*;` already covers it in this file).

- [ ] **Step 3: Run the tests to verify they fail**

Run: `.\mvnw -q test -Dtest=UrlServiceImplTest`
Expected: FAIL. `create_aliasHeldByAnotherUser_sameOriginalUrl_throwsBadRequest` fails because the current code reuses the row, and the `findByOriginalUrlAndCustomAliasIsNullAndOwnerSub` stubs are reported as unnecessary because `create()` still calls the un-scoped method.

- [ ] **Step 4: Add `ownerSub` to `Url.createNew`**

Replace the factory method in `model/Url.java`:

```java
    public static Url createNew(String originalUrl, String domain, String description, String tags,
                                String customAlias, String ownerSub) {
        Url url = new Url();
        url.originalUrl = originalUrl;
        url.domain = domain;
        url.expiredAt = LocalDateTime.now().plus(DEFAULT_EXPIRY);
        url.description = description;
        url.customAlias = customAlias;
        url.tags = tags;
        url.ownerSub = ownerSub;
        if (customAlias != null && !customAlias.isBlank()) {
            url.shortCode = customAlias;
        }
        return url;
    }
```

- [ ] **Step 5: Rewrite `create`**

Replace the whole method in `UrlServiceImpl`:

```java
    @Override
    @Transactional
    public UrlResponse create(UrlRequest request) {
        String ownerSub = currentUserProvider.require().sub();
        String originalUrl = request.getOriginalUrl();
        String customAlias = request.getCustomAlias();

        if (StringUtils.hasText(customAlias)) {
            Optional<Url> existedUrl = urlRepository.findByCustomAlias(customAlias);

            if (existedUrl.isPresent()) {
                Url existing = existedUrl.get();
                // Reuse only when the alias points at the same URL AND belongs to this caller.
                // short_code is a global namespace, so an alias held by anyone else — including a
                // shared row — is a conflict, never a reuse.
                if (existing.getOriginalUrl().equals(originalUrl)
                        && ownerSub.equals(existing.getOwnerSub())) {
                    renewIfExpired(existing);
                    return urlMapper.toResponse(existing);
                }
                throw new BadRequestException("Custom alias already in use");
            } else {
                Url entity = Url.createNew(originalUrl, URL_LOCAL, request.getDescription(),
                        request.getTags(), customAlias, ownerSub);
                try {
                    urlRepository.save(entity);
                } catch (DataIntegrityViolationException ex) {
                    throw new BadRequestException("Custom alias already in use");
                }
                // save cache
                cacheUrl(entity);
                return urlMapper.toResponse(entity);
            }
        } else {
            Optional<Url> existing = urlRepository
                    .findByOriginalUrlAndCustomAliasIsNullAndOwnerSub(originalUrl, ownerSub);
            if (existing.isPresent()) {
                Url entity = existing.get();
                renewIfExpired(entity);
                return urlMapper.toResponse(entity);
            }
            Url entity = Url.createNew(originalUrl, URL_LOCAL, request.getDescription(),
                    request.getTags(), customAlias, ownerSub);
            urlRepository.save(entity);

            String shortCode = base62Service.generateShortCode(entity.getId());
            entity.setShortCode(shortCode);
            urlRepository.save(entity);
            // save cache
            cacheUrl(entity);
            return urlMapper.toResponse(entity);
        }
    }
```

- [ ] **Step 6: Run the tests to verify they pass**

Run: `.\mvnw -q test -Dtest=UrlServiceImplTest`
Expected: PASS, including the three new tests.

- [ ] **Step 7: Commit**

```bash
git add src/main/java/com/hhh/url/shorter_url/model/Url.java src/main/java/com/hhh/url/shorter_url/service/impl/UrlServiceImpl.java src/test/java/com/hhh/url/shorter_url/service/impl/UrlServiceImplTest.java
git commit -m "feat(auth): stamp the caller as url owner and scope de-dup per owner"
```

---

## Task 6: Authorize update and delete

**Files:**
- Modify: `src/main/java/com/hhh/url/shorter_url/service/impl/UrlServiceImpl.java`
- Modify: `src/test/java/com/hhh/url/shorter_url/service/impl/UrlServiceImplOwnershipTest.java`

**Interfaces:**
- Consumes: `requireOwnerRef` (Task 3), `UrlAccessPolicy.assertCanWrite` (Phase 2).
- Produces: no new API.

The existing `@CacheEvict(value = "url_details", key = "#id")` annotations stay exactly as they are — evicting a region another bean populates is fine, the cache name is what matters. All Redis `url_redirect` handling in these methods stays untouched, including its fail-open `try/catch`.

- [ ] **Step 1: Write the failing tests**

Append to `UrlServiceImplOwnershipTest`. Add imports `com.hhh.url.shorter_url.dto.request.UrlRequest`, `com.hhh.url.shorter_url.exception.ForbiddenException`.

```java
    @Test
    void update_sharedRow_isForbiddenForANonAdmin() {
        when(currentUserProvider.require()).thenReturn(new CurrentUser("sub-me", false));
        when(urlRepository.findOwnerRefById(8L)).thenReturn(Optional.of(new OwnerRef(8L, null)));

        assertThrows(ForbiddenException.class, () -> urlService.update(8L, new UrlRequest()));

        verify(urlRepository, never()).findById(8L);
    }

    @Test
    void update_anotherUsersRow_isNotFoundNotForbidden() {
        when(currentUserProvider.require()).thenReturn(new CurrentUser("sub-me", false));
        when(urlRepository.findOwnerRefById(9L)).thenReturn(Optional.of(new OwnerRef(9L, "sub-other")));

        assertThrows(ResourceNotFoundException.class, () -> urlService.update(9L, new UrlRequest()));
    }

    @Test
    void delete_sharedRow_isForbiddenForANonAdmin() {
        when(currentUserProvider.require()).thenReturn(new CurrentUser("sub-me", false));
        when(urlRepository.findOwnerRefById(8L)).thenReturn(Optional.of(new OwnerRef(8L, null)));

        assertThrows(ForbiddenException.class, () -> urlService.delete(8L));

        verify(urlRepository, never()).delete(any());
    }

    @Test
    void delete_anotherUsersRow_isNotFoundNotForbidden() {
        when(currentUserProvider.require()).thenReturn(new CurrentUser("sub-me", false));
        when(urlRepository.findOwnerRefById(9L)).thenReturn(Optional.of(new OwnerRef(9L, "sub-other")));

        assertThrows(ResourceNotFoundException.class, () -> urlService.delete(9L));

        verify(urlRepository, never()).delete(any());
    }

    @Test
    void delete_ownRow_proceeds() {
        Url row = new Url();
        row.setOwnerSub("sub-me");
        row.setShortCode("abc123");
        when(currentUserProvider.require()).thenReturn(new CurrentUser("sub-me", false));
        when(urlRepository.findOwnerRefById(7L)).thenReturn(Optional.of(new OwnerRef(7L, "sub-me")));
        when(urlRepository.findById(7L)).thenReturn(Optional.of(row));

        urlService.delete(7L);

        verify(urlRepository).delete(row);
    }
```

Add the static import `org.mockito.ArgumentMatchers.any`.

- [ ] **Step 2: Run the tests to verify they fail**

Run: `.\mvnw -q test -Dtest=UrlServiceImplOwnershipTest`
Expected: FAIL — `update_sharedRow_isForbiddenForANonAdmin` gets a `ResourceNotFoundException` (or an unnecessary-stub error) because `update` never consults the policy.

- [ ] **Step 3: Add the assertion to both methods**

In `UrlServiceImpl.update`, insert as the **first** statement of the method body, before the existing `findById`:

```java
        urlAccessPolicy.assertCanWrite(currentUserProvider.require(), requireOwnerRef(id));
```

In `UrlServiceImpl.delete`, insert the identical line as the first statement.

Nothing else in either method changes.

- [ ] **Step 4: Run the tests to verify they pass**

Run: `.\mvnw -q test -Dtest=UrlServiceImplOwnershipTest`
Expected: PASS, 12 tests.

- [ ] **Step 5: Run the full suite**

Run: `.\mvnw -q test`
Expected: PASS.

- [ ] **Step 6: Commit**

```bash
git add src/main/java/com/hhh/url/shorter_url/service/impl/UrlServiceImpl.java src/test/java/com/hhh/url/shorter_url/service/impl/UrlServiceImplOwnershipTest.java
git commit -m "feat(auth): require write permission for url update and delete"
```

---

## Task 7: Phase gate — verify ownership end to end

Needs two access tokens. Mint one for `admin` and one for `user` (see the index file).

- [ ] **Step 1: Start the application**

```powershell
docker-compose up -d
.\mvnw spring-boot:run
```

- [ ] **Step 2: Create a URL as `user` and confirm the owner is stamped**

```powershell
curl.exe -s -X POST http://localhost:8080/api/v1/urls `
  -H "Authorization: Bearer $userToken" -H "Content-Type: application/json" `
  -d '{\"originalUrl\":\"https://example.com/user-one\"}'
```
Expected: `201`, and `data.ownerSub` equal to `user`'s `sub`.

- [ ] **Step 3: Confirm de-dup is per-owner**

Repeat Step 2 with `$adminToken` and the **same** `originalUrl`.
Expected: `201` with a **different** `shortCode` and `data.ownerSub` equal to `admin`'s `sub`. Previously this returned `user`'s row.

- [ ] **Step 4: Confirm the list is scoped**

```powershell
curl.exe -s -H "Authorization: Bearer $userToken" "http://localhost:8080/api/v1/urls?size=100"
```
Expected: `user`'s own row plus the seeded rows (whose `ownerSub` is `null`) — **not** `admin`'s row from Step 3.

Then as admin:
```powershell
curl.exe -s -H "Authorization: Bearer $adminToken" "http://localhost:8080/api/v1/urls?size=100"
```
Expected: everything, including `user`'s row.

- [ ] **Step 5: Confirm 404 for another user's row**

Take the id of `admin`'s row from Step 3, then:
```powershell
curl.exe -i -H "Authorization: Bearer $userToken" http://localhost:8080/api/v1/urls/<adminRowId>
```
Expected: `404`, **not** 403.

- [ ] **Step 6: Confirm the cache cannot leak**

As admin, `GET /api/v1/urls/<adminRowId>` twice (the second is a `url_details` cache hit — the log shows no second SQL select). Then repeat Step 5 with `$userToken`.
Expected: still `404`. If this returns the row, the `@Cacheable` fetch is being reached before authorization — re-check Task 3.

- [ ] **Step 7: Confirm 403 on a shared row**

Pick any seeded row id (its `ownerSub` is `null`):
```powershell
curl.exe -i -X DELETE -H "Authorization: Bearer $userToken" http://localhost:8080/api/v1/urls/1
```
Expected: `403` with message `Shared URLs can only be modified by an administrator`.

Same call with `$adminToken`: expected `200`.

- [ ] **Step 8: Confirm the redirect hot path is untouched**

```powershell
curl.exe -i http://localhost:8080/<shortCodeFromStep2>
```
Expected: `200` with the original URL, **no** `Authorization` header needed.

- [ ] **Step 9: Proceed**

Continue to [Phase 4](2026-07-28-cognito-auth-phase-4-bulk-and-docs.md).

---

## Phase 3 exit criteria

- [ ] `.\mvnw test` passes.
- [ ] New URLs carry the creator's `sub` in `owner_sub`; `UrlResponse.ownerSub` is returned.
- [ ] Two users shortening the same target get two different short codes.
- [ ] An alias held by another user or by a shared row is a 400, not a reuse.
- [ ] `GET /api/v1/urls` is owner-scoped for non-admins; admins see everything.
- [ ] Another user's row is 404 even when its `url_details` entry is warm.
- [ ] A shared row is 403 on write for a non-admin, 200 for an admin.
- [ ] `GET /{shortCode}` still works with no token.
