# Phase 4 — Bulk Import Ownership and Documentation

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Index:** [2026-07-28-cognito-auth-plan.md](2026-07-28-cognito-auth-plan.md) — **read its Global Constraints before starting.**
**Prerequisite:** Phase 3 complete and its exit criteria met.

**Goal:** Carry the owner through the asynchronous Spring Batch import, scope batch status to its owner, and update the project documentation.

**Architecture:** `jobLauncher.run()` hands the job to `AsyncConfig`'s `batchExecutor`, and `SecurityContextHolder` is thread-local — the batch thread sees an empty context. The owner is therefore read in the **request thread** inside `createBatch()` and carried as an `ownerSub` **job parameter**, which the already-`@StepScope` writer resolves the same way it resolves `objectStoragePath` and `batchId` today.

---

## File Structure

| File | Responsibility |
|---|---|
| `security/UrlAccessPolicy.java` (modify) | Add `canReadOwnedBy` so the read rule has one definition across resource types |
| `service/impl/BulkUrlServiceImpl.java` (modify) | Capture the owner, stamp the batch, pass the job parameter, scope status reads |
| `batch/config/UrlBatchJobConfig.java` (modify) | Resolve `ownerSub` from job parameters into the writer |
| `batch/writer/UrlBatchItemWriter.java` (modify) | Stamp new rows, scope Case A/B to the importer |
| `CLAUDE.md` (modify) | Document the auth layer and ownership rules |
| `README.md` (modify) | Document auth on the API reference |

**Naming note:** `UrlAccessPolicy` gains a method used for import batches, so its name becomes slightly narrow. Leave it — a rename touches Phases 2 and 3 for no behavioural gain. If a third resource type gains ownership, rename it to `OwnershipPolicy` then.

---

## Task 1: Generalise the read rule

**Files:**
- Modify: `src/main/java/com/hhh/url/shorter_url/security/UrlAccessPolicy.java`
- Modify: `src/test/java/com/hhh/url/shorter_url/security/UrlAccessPolicyTest.java`

**Interfaces:**
- Consumes: `CurrentUser`, `OwnerRef`.
- Produces: `boolean canReadOwnedBy(CurrentUser user, String ownerSub)`. Task 3 uses it for import batches. `canRead(CurrentUser, OwnerRef)` is refactored to delegate to it, so both call sites share one definition of "readable".

- [ ] **Step 1: Write the failing tests**

Append to `UrlAccessPolicyTest`, inside the top-level class body (not inside a `@Nested` class):

```java
    @Nested
    class ReadRuleOverARawOwnerValue {

        @Test
        void userCanReadTheirOwn() {
            assertTrue(policy.canReadOwnedBy(USER, "sub-me"));
        }

        @Test
        void userCanReadAnUnownedResource() {
            assertTrue(policy.canReadOwnedBy(USER, null));
        }

        @Test
        void userCannotReadSomeoneElses() {
            assertFalse(policy.canReadOwnedBy(USER, "sub-other"));
        }

        @Test
        void adminCanReadAnything() {
            assertTrue(policy.canReadOwnedBy(ADMIN, "sub-other"));
        }

        @Test
        void theOwnerRefOverloadAgreesWithIt() {
            assertEquals(policy.canReadOwnedBy(USER, SOMEONE_ELSES.ownerSub()),
                    policy.canRead(USER, SOMEONE_ELSES));
            assertEquals(policy.canReadOwnedBy(USER, SHARED.ownerSub()),
                    policy.canRead(USER, SHARED));
        }
    }
```

Add the static import `org.junit.jupiter.api.Assertions.assertEquals` if the file does not already have it.

- [ ] **Step 2: Run the tests to verify they fail**

Run: `.\mvnw -q test -Dtest=UrlAccessPolicyTest`
Expected: compilation failure — `cannot find symbol: method canReadOwnedBy`.

- [ ] **Step 3: Add the method and delegate**

In `UrlAccessPolicy`, add the new method and rewrite `canRead(CurrentUser, OwnerRef)` to use it:

```java
    /**
     * The read rule expressed over a bare owner value, for owned resources that are not URLs — the
     * import batches. Keeps "readable" defined exactly once.
     */
    public boolean canReadOwnedBy(CurrentUser user, String ownerSub) {
        return user.admin()
                || ownerSub == null
                || user.sub().equals(ownerSub);
    }

    public boolean canRead(CurrentUser user, OwnerRef owner) {
        return canReadOwnedBy(user, owner.ownerSub());
    }
```

`canWrite`, `assertCanRead`, and `assertCanWrite` are unchanged.

- [ ] **Step 4: Run the tests to verify they pass**

Run: `.\mvnw -q test -Dtest=UrlAccessPolicyTest`
Expected: PASS, 20 tests.

- [ ] **Step 5: Commit**

```bash
git add src/main/java/com/hhh/url/shorter_url/security/UrlAccessPolicy.java src/test/java/com/hhh/url/shorter_url/security/UrlAccessPolicyTest.java
git commit -m "refactor(auth): express the read rule over a bare owner value"
```

---

## Task 2: Capture the owner when a batch is created

**Files:**
- Modify: `src/main/java/com/hhh/url/shorter_url/service/impl/BulkUrlServiceImpl.java`
- Test: `src/test/java/com/hhh/url/shorter_url/service/impl/BulkUrlServiceImplTest.java`

**Interfaces:**
- Consumes: `CurrentUserProvider.require()` (Phase 2), `UrlFileBatches.builder().ownerSub(...)` (Phase 2 Task 1).
- Produces: the job parameter **named exactly `ownerSub`**, which Task 4 reads via `#{jobParameters['ownerSub']}`. A mismatch here is silent — the writer would receive `null` and stamp unowned rows.

**Why a job parameter and not the security context:** by the time the step runs, execution has moved to `AsyncConfig`'s `batchExecutor` thread, where `SecurityContextHolder` is empty. Adding an extra identifying parameter is safe because `createBatch` already adds `.addLong("timestamp", System.currentTimeMillis())`, so no two launches share a `JobInstance` and `JobInstanceAlreadyCompleteException` cannot occur.

- [ ] **Step 1: Write the failing test**

File: `src/test/java/com/hhh/url/shorter_url/service/impl/BulkUrlServiceImplTest.java`

```java
package com.hhh.url.shorter_url.service.impl;

import com.hhh.url.shorter_url.dto.request.ImportFileRequest;
import com.hhh.url.shorter_url.model.batch.UrlFileBatches;
import com.hhh.url.shorter_url.repository.UrlFileBatchRepository;
import com.hhh.url.shorter_url.security.CurrentUser;
import com.hhh.url.shorter_url.security.CurrentUserProvider;
import com.hhh.url.shorter_url.security.UrlAccessPolicy;
import com.hhh.url.shorter_url.service.ObjectStorageService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.Spy;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.batch.core.Job;
import org.springframework.batch.core.JobParameters;
import org.springframework.batch.core.launch.JobLauncher;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class BulkUrlServiceImplTest {

    private static final String OWNER_SUB = "sub-me";

    @Mock
    private UrlFileBatchRepository batchRepository;

    @Mock
    private ObjectStorageService objectStorageService;

    @Mock
    private JobLauncher jobLauncher;

    @Mock
    private Job urlImportJob;

    @Mock
    private CurrentUserProvider currentUserProvider;

    @Spy
    private UrlAccessPolicy urlAccessPolicy = new UrlAccessPolicy();

    @InjectMocks
    private BulkUrlServiceImpl bulkUrlService;

    private static ImportFileRequest request() {
        ImportFileRequest request = new ImportFileRequest();
        request.setObjectUrl("imports/file.xlsx");
        request.setFileName("file.xlsx");
        return request;
    }

    private static UrlFileBatches savedBatch(UUID id) {
        UrlFileBatches batch = UrlFileBatches.builder().build();
        batch.setId(id);
        return batch;
    }

    @Test
    void createBatch_stampsTheCallerOnTheBatchRow() throws Exception {
        UUID batchId = UUID.randomUUID();
        when(currentUserProvider.require()).thenReturn(new CurrentUser(OWNER_SUB, false));
        when(objectStorageService.verifyObject("imports/file.xlsx")).thenReturn(true);
        when(batchRepository.save(any(UrlFileBatches.class))).thenReturn(savedBatch(batchId));

        bulkUrlService.createBatch(request());

        ArgumentCaptor<UrlFileBatches> captor = ArgumentCaptor.forClass(UrlFileBatches.class);
        verify(batchRepository).save(captor.capture());
        assertEquals(OWNER_SUB, captor.getValue().getOwnerSub());
    }

    @Test
    void createBatch_passesOwnerSubAsAJobParameter() throws Exception {
        UUID batchId = UUID.randomUUID();
        when(currentUserProvider.require()).thenReturn(new CurrentUser(OWNER_SUB, false));
        when(objectStorageService.verifyObject("imports/file.xlsx")).thenReturn(true);
        when(batchRepository.save(any(UrlFileBatches.class))).thenReturn(savedBatch(batchId));

        bulkUrlService.createBatch(request());

        ArgumentCaptor<JobParameters> captor = ArgumentCaptor.forClass(JobParameters.class);
        verify(jobLauncher).run(eq(urlImportJob), captor.capture());
        JobParameters parameters = captor.getValue();
        assertEquals(OWNER_SUB, parameters.getString("ownerSub"));
        assertEquals(batchId.toString(), parameters.getString("batchId"));
        assertEquals("imports/file.xlsx", parameters.getString("objectStoragePath"));
    }
}
```

- [ ] **Step 2: Run the test to verify it fails**

Run: `.\mvnw -q test -Dtest=BulkUrlServiceImplTest`
Expected: FAIL — `createBatch_stampsTheCallerOnTheBatchRow` asserts `sub-me` but gets `null`; the `currentUserProvider` stub is also reported as unnecessary.

- [ ] **Step 3: Implement**

In `BulkUrlServiceImpl`, add two fields to the `@RequiredArgsConstructor` block:

```java
    private final CurrentUserProvider currentUserProvider;
    private final UrlAccessPolicy urlAccessPolicy;
```

New imports: `com.hhh.url.shorter_url.security.CurrentUser`, `com.hhh.url.shorter_url.security.CurrentUserProvider`, `com.hhh.url.shorter_url.security.UrlAccessPolicy`.

In `createBatch`, read the caller as the first statement of the method:

```java
        // Read on the request thread: SecurityContextHolder is thread-local and the batch executor
        // thread cannot see it.
        String ownerSub = currentUserProvider.require().sub();
```

Add `.ownerSub(ownerSub)` to the `UrlFileBatches.builder()` chain, after `.failedRecords(0)`:

```java
                .failedRecords(0)
                .ownerSub(ownerSub)
                .build();
```

Add the parameter to the `JobParametersBuilder` chain, after `.addString("batchId", batchId.toString())`:

```java
                .addString("ownerSub", ownerSub)
```

The parameter name must be exactly `ownerSub` — Task 4 resolves it by that string.

- [ ] **Step 4: Run the test to verify it passes**

Run: `.\mvnw -q test -Dtest=BulkUrlServiceImplTest`
Expected: PASS, 2 tests.

- [ ] **Step 5: Commit**

```bash
git add src/main/java/com/hhh/url/shorter_url/service/impl/BulkUrlServiceImpl.java src/test/java/com/hhh/url/shorter_url/service/impl/BulkUrlServiceImplTest.java
git commit -m "feat(auth): stamp the importer on the batch and pass ownerSub as a job parameter"
```

---

## Task 3: Scope batch status to its owner

**Files:**
- Modify: `src/main/java/com/hhh/url/shorter_url/service/impl/BulkUrlServiceImpl.java`
- Modify: `src/test/java/com/hhh/url/shorter_url/service/impl/BulkUrlServiceImplTest.java`

**Interfaces:**
- Consumes: `UrlAccessPolicy.canReadOwnedBy` (Task 1).
- Produces: no new API.

Batch UUIDs are unguessable, so this is defence in depth rather than a closed hole — but leaving one endpoint outside the ownership model is the kind of inconsistency that gets copied into the next endpoint. Batches created before Phase 4 have `owner_sub = NULL` and stay readable by everyone, consistent with the shared-row rule.

- [ ] **Step 1: Write the failing tests**

Append to `BulkUrlServiceImplTest`. Add imports `com.hhh.url.shorter_url.dto.response.BatchStatusResponse`, `com.hhh.url.shorter_url.exception.ResourceNotFoundException`, `com.hhh.url.shorter_url.util.BatchStatus`, `java.util.Optional`, and the static import `org.junit.jupiter.api.Assertions.assertThrows`.

```java
    private static UrlFileBatches batchOwnedBy(String ownerSub) {
        UrlFileBatches batch = UrlFileBatches.builder()
                .status(BatchStatus.COMPLETED)
                .processedRecords(10)
                .successRecords(9)
                .failedRecords(1)
                .ownerSub(ownerSub)
                .build();
        batch.setId(UUID.randomUUID());
        return batch;
    }

    @Test
    void getBatchStatus_ownBatch_isReturned() {
        UrlFileBatches batch = batchOwnedBy(OWNER_SUB);
        when(currentUserProvider.require()).thenReturn(new CurrentUser(OWNER_SUB, false));
        when(batchRepository.findById(batch.getId())).thenReturn(Optional.of(batch));

        BatchStatusResponse response = bulkUrlService.getBatchStatus(batch.getId());

        assertEquals("COMPLETED", response.status());
        assertEquals(9, response.success());
    }

    @Test
    void getBatchStatus_anotherUsersBatch_isNotFound() {
        UrlFileBatches batch = batchOwnedBy("sub-other");
        when(currentUserProvider.require()).thenReturn(new CurrentUser(OWNER_SUB, false));
        when(batchRepository.findById(batch.getId())).thenReturn(Optional.of(batch));

        assertThrows(ResourceNotFoundException.class,
                () -> bulkUrlService.getBatchStatus(batch.getId()));
    }

    @Test
    void getBatchStatus_unownedLegacyBatch_isReadable() {
        UrlFileBatches batch = batchOwnedBy(null);
        when(currentUserProvider.require()).thenReturn(new CurrentUser(OWNER_SUB, false));
        when(batchRepository.findById(batch.getId())).thenReturn(Optional.of(batch));

        assertEquals("COMPLETED", bulkUrlService.getBatchStatus(batch.getId()).status());
    }

    @Test
    void getBatchStatus_adminReadsAnyBatch() {
        UrlFileBatches batch = batchOwnedBy("sub-other");
        when(currentUserProvider.require()).thenReturn(new CurrentUser("sub-admin", true));
        when(batchRepository.findById(batch.getId())).thenReturn(Optional.of(batch));

        assertEquals("COMPLETED", bulkUrlService.getBatchStatus(batch.getId()).status());
    }
```

- [ ] **Step 2: Run the tests to verify they fail**

Run: `.\mvnw -q test -Dtest=BulkUrlServiceImplTest`
Expected: FAIL — `getBatchStatus_anotherUsersBatch_isNotFound` returns a response instead of throwing.

- [ ] **Step 3: Implement**

In `getBatchStatus`, insert the check between the `findById` lookup and building the response:

```java
        UrlFileBatches batch = batchRepository.findById(batchId)
                .orElseThrow(() -> new ResourceNotFoundException("Batch not found with id: " + batchId));

        // 404 rather than 403: a batch the caller does not own must not be confirmed to exist.
        if (!urlAccessPolicy.canReadOwnedBy(currentUserProvider.require(), batch.getOwnerSub())) {
            throw new ResourceNotFoundException("Batch not found with id: " + batchId);
        }
```

- [ ] **Step 4: Run the tests to verify they pass**

Run: `.\mvnw -q test -Dtest=BulkUrlServiceImplTest`
Expected: PASS, 6 tests.

- [ ] **Step 5: Commit**

```bash
git add src/main/java/com/hhh/url/shorter_url/service/impl/BulkUrlServiceImpl.java src/test/java/com/hhh/url/shorter_url/service/impl/BulkUrlServiceImplTest.java
git commit -m "feat(auth): scope batch status reads to the batch owner"
```

---

## Task 4: Thread the owner into the batch writer

**Files:**
- Modify: `src/main/java/com/hhh/url/shorter_url/batch/config/UrlBatchJobConfig.java`
- Modify: `src/main/java/com/hhh/url/shorter_url/batch/writer/UrlBatchItemWriter.java`
- Test: `src/test/java/com/hhh/url/shorter_url/batch/writer/UrlBatchItemWriterTest.java`

**Interfaces:**
- Consumes: the `ownerSub` job parameter (Task 2), `UrlRepository.findByOriginalUrlInAndCustomAliasIsNullAndOwnerSub` (Phase 3 Task 1).
- Produces: `UrlBatchItemWriter(UrlRepository, UrlFileBatchRecordRepository, Base62Service, String ownerSub)` — the owner is the **fourth and last** constructor argument.

**Revised de-dup case table:**

| Case | Condition | Outcome |
|---|---|---|
| A | No alias, `originalUrl` already exists **for this importer** | Reuse existing row |
| B | Alias exists, same `originalUrl`, **same owner** | Reuse existing row |
| C | Alias exists, and either `originalUrl` differs **or the owner differs** (including a shared row) | FAILED |
| D | Everything else | Insert with `owner_sub = ownerSub` |

The alias lookup stays global — `short_code` is one namespace for the whole service — but reuse now also requires an owner match, so an import can never attach another user's row to its results.

Owner-scoping the Case A lookup also *narrows* the pre-existing `Collectors.toMap(Url::getOriginalUrl, ...)` duplicate-key exposure, since two rows with the same `originalUrl` and no alias can no longer collide across different owners. No change is needed there.

The writer bean is already `@StepScope`, so this follows the exact pattern `urlExcelItemReader` uses for `objectStoragePath`.

- [ ] **Step 1: Write the failing test**

File: `src/test/java/com/hhh/url/shorter_url/batch/writer/UrlBatchItemWriterTest.java`

```java
package com.hhh.url.shorter_url.batch.writer;

import com.hhh.url.shorter_url.batch.dto.ProcessedUrlRow;
import com.hhh.url.shorter_url.model.Url;
import com.hhh.url.shorter_url.model.batch.UrlFileBatchRecords;
import com.hhh.url.shorter_url.model.batch.UrlFileBatches;
import com.hhh.url.shorter_url.repository.UrlFileBatchRecordRepository;
import com.hhh.url.shorter_url.repository.UrlRepository;
import com.hhh.url.shorter_url.service.Base62Service;
import com.hhh.url.shorter_url.util.RecordStatus;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.batch.item.Chunk;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class UrlBatchItemWriterTest {

    private static final String OWNER_SUB = "sub-importer";

    @Mock
    private UrlRepository urlRepository;

    @Mock
    private UrlFileBatchRecordRepository recordRepository;

    @Mock
    private Base62Service base62Service;

    private UrlBatchItemWriter writer;

    @BeforeEach
    void setUp() {
        writer = new UrlBatchItemWriter(urlRepository, recordRepository, base62Service, OWNER_SUB);
    }

    private static ProcessedUrlRow row(String originalUrl, String customAlias) {
        return new ProcessedUrlRow(1, originalUrl, customAlias, null, null, null,
                RecordStatus.PENDING, null, new UrlFileBatches());
    }

    @SuppressWarnings("unchecked")
    private List<Url> capturedInsertedUrls() {
        ArgumentCaptor<List<Url>> captor = ArgumentCaptor.forClass(List.class);
        verify(urlRepository).saveAllAndFlush(captor.capture());
        return captor.getValue();
    }

    @SuppressWarnings("unchecked")
    private List<UrlFileBatchRecords> capturedRecords() {
        ArgumentCaptor<List<UrlFileBatchRecords>> captor = ArgumentCaptor.forClass(List.class);
        verify(recordRepository).saveAll(captor.capture());
        return captor.getValue();
    }

    @Test
    void newRowsAreStampedWithTheImporter() {
        when(urlRepository.findByOriginalUrlInAndCustomAliasIsNullAndOwnerSub(anyList(), eq(OWNER_SUB)))
                .thenReturn(List.of());
        when(base62Service.generateShortCode(anyLong())).thenReturn("abc123");

        writer.write(new Chunk<>(List.of(row("https://example.com", null))));

        assertEquals(1, capturedInsertedUrls().size());
        assertEquals(OWNER_SUB, capturedInsertedUrls().get(0).getOwnerSub());
    }

    @Test
    void caseALookupIsScopedToTheImporter() {
        when(urlRepository.findByOriginalUrlInAndCustomAliasIsNullAndOwnerSub(
                List.of("https://example.com"), OWNER_SUB)).thenReturn(List.of());
        when(base62Service.generateShortCode(anyLong())).thenReturn("abc123");

        writer.write(new Chunk<>(List.of(row("https://example.com", null))));

        // The un-scoped variant must no longer be used — it would reuse another user's row.
        verify(urlRepository).findByOriginalUrlInAndCustomAliasIsNullAndOwnerSub(
                List.of("https://example.com"), OWNER_SUB);
    }

    @Test
    void aliasHeldByTheImporterForTheSameUrlIsReused() {
        Url mine = new Url();
        mine.setOriginalUrl("https://example.com");
        mine.setCustomAlias("promo");
        mine.setShortCode("promo");
        mine.setOwnerSub(OWNER_SUB);
        when(urlRepository.findByCustomAliasIn(List.of("promo"))).thenReturn(List.of(mine));

        writer.write(new Chunk<>(List.of(row("https://example.com", "promo"))));

        assertEquals(RecordStatus.SUCCESS, capturedRecords().get(0).getStatus());
        assertEquals("promo", capturedRecords().get(0).getShortCode());
    }

    @Test
    void aliasHeldByAnotherOwnerFailsEvenForTheSameUrl() {
        Url theirs = new Url();
        theirs.setOriginalUrl("https://example.com");
        theirs.setCustomAlias("promo");
        theirs.setShortCode("promo");
        theirs.setOwnerSub("sub-someone-else");
        when(urlRepository.findByCustomAliasIn(List.of("promo"))).thenReturn(List.of(theirs));

        writer.write(new Chunk<>(List.of(row("https://example.com", "promo"))));

        UrlFileBatchRecords record = capturedRecords().get(0);
        assertEquals(RecordStatus.FAILED, record.getStatus());
        assertTrue(record.getErrorMessage().contains("promo"));
    }

    @Test
    void aliasHeldByASharedRowFails() {
        Url shared = new Url();
        shared.setOriginalUrl("https://example.com");
        shared.setCustomAlias("promo");
        shared.setShortCode("promo");
        when(urlRepository.findByCustomAliasIn(List.of("promo"))).thenReturn(List.of(shared));

        writer.write(new Chunk<>(List.of(row("https://example.com", "promo"))));

        assertEquals(RecordStatus.FAILED, capturedRecords().get(0).getStatus());
    }
}
```

- [ ] **Step 2: Run the test to verify it fails**

Run: `.\mvnw -q test -Dtest=UrlBatchItemWriterTest`
Expected: compilation failure — no four-argument `UrlBatchItemWriter` constructor.

- [ ] **Step 3: Update the writer**

In `UrlBatchItemWriter`, add the field and constructor parameter:

```java
    private final UrlRepository urlRepository;
    private final UrlFileBatchRecordRepository recordRepository;
    private final Base62Service base62Service;
    /** Cognito {@code sub} of the user who launched this import; supplied as a job parameter. */
    private final String ownerSub;

    public UrlBatchItemWriter(UrlRepository urlRepository,
                              UrlFileBatchRecordRepository recordRepository,
                              Base62Service base62Service,
                              String ownerSub) {
        this.urlRepository = urlRepository;
        this.recordRepository = recordRepository;
        this.base62Service = base62Service;
        this.ownerSub = ownerSub;
    }
```

Scope the Case A lookup in `persistPendingRecords`:

```java
        // Case A lookup: originalUrl → existing Url (no alias), owned by this importer
        Map<String, Url> existingByOriginalUrl = noAliasUrls.isEmpty()
                ? Map.of()
                : urlRepository
                        .findByOriginalUrlInAndCustomAliasIsNullAndOwnerSub(noAliasUrls, ownerSub)
                        .stream().collect(Collectors.toMap(Url::getOriginalUrl, u -> u));
```

Require an owner match for Case B, in the alias branch of the classification loop:

```java
            } else {
                Url existing = existingByAlias.get(row.customAlias());
                if (existing != null
                        && existing.getOriginalUrl().equals(row.originalUrl())
                        && ownerSub.equals(existing.getOwnerSub())) {
                    reusedRows.add(row);           // Case B
                } else if (existing != null) {
                    // Case C — the alias is taken: by a different URL, or by another owner. Short
                    // codes are a single global namespace, so the importer cannot have it either way.
                    caseC_failed.add(row);
                } else {
                    toInsert.add(row);             // Case D or brand new
                }
            }
```

Update the Case C error message so it is accurate for both reasons:

```java
                            .errorMessage("Custom alias '" + row.customAlias() + "' is already in use")
```

Stamp new rows in the insert step:

```java
                    url.setDescription(row.description());
                    url.setTags(row.tags());
                    url.setOwnerSub(ownerSub);
                    return url;
```

- [ ] **Step 4: Update the writer bean definition**

In `UrlBatchJobConfig.urlBatchItemWriter`, resolve the job parameter and pass it through — mirroring `urlExcelItemReader`:

```java
    /**
     * Step-scoped writer; {@code ownerSub} is resolved from job parameters at runtime because the
     * batch runs on the async executor, where the security context is empty.
     */
    @Bean
    @StepScope
    public UrlBatchItemWriter urlBatchItemWriter(
            UrlRepository urlRepository,
            UrlFileBatchRecordRepository recordRepository,
            Base62Service base62Service,
            @Value("#{jobParameters['ownerSub']}") String ownerSub) {
        return new UrlBatchItemWriter(urlRepository, recordRepository, base62Service, ownerSub);
    }
```

- [ ] **Step 5: Run the test to verify it passes**

Run: `.\mvnw -q test -Dtest=UrlBatchItemWriterTest`
Expected: PASS, 5 tests.

- [ ] **Step 6: Run the full suite**

Run: `.\mvnw -q test`
Expected: PASS.

- [ ] **Step 7: Commit**

```bash
git add src/main/java/com/hhh/url/shorter_url/batch/writer/UrlBatchItemWriter.java src/main/java/com/hhh/url/shorter_url/batch/config/UrlBatchJobConfig.java src/test/java/com/hhh/url/shorter_url/batch/writer/UrlBatchItemWriterTest.java
git commit -m "feat(auth): stamp imported urls with the importer and scope batch de-dup"
```

---

## Task 5: Documentation

**Files:**
- Modify: `CLAUDE.md`
- Modify: `README.md`

**Interfaces:** none.

`CLAUDE.md` is the file future sessions read first; leaving it describing an unauthenticated API is the single most expensive omission in this plan.

- [ ] **Step 1: Add an auth section to `CLAUDE.md`**

Under `## Architecture`, after the `### Layers` list, insert:

```markdown
### Authentication and ownership

The app is a stateless **OAuth2 Resource Server** over an AWS Cognito user pool (Terraform in
`infra/cognito/`; live issuer/client values in `infra/env/command.md`). Cognito owns login, refresh,
MFA and password reset — the backend only validates the **access token** it is handed and never calls
Cognito per request.

- `config/SecurityConfig` builds the filter chain and the `JwtDecoder`. The decoder is assembled by
  hand rather than from `JwtDecoders.fromIssuerLocation(...)` because **Cognito access tokens carry no
  `aud` claim**: audience is enforced as `client_id`, and `token_use` is pinned to `access` so an ID
  token cannot be used against the API. Both checks use `security/ClaimEqualsValidator`.
- `security/CognitoJwtAuthenticationConverter` maps `cognito:groups` to `ROLE_` + uppercased group
  (`admin` → `ROLE_ADMIN`) and leaves the principal name as `sub`, so
  `authentication.getName()` **is** `urls.owner_sub`. There is no `ROLE_USER` — being authenticated is
  sufficient.
- Public: `GET /{shortCode}`, `/actuator/health/**`, `/actuator/info`. Authenticated: all of
  `/api/v1/**`. Anything else is `denyAll`, so a new endpoint fails closed.
- 401/403 raised inside the filter chain are rendered as `ApiResponse` JSON by
  `security/JsonAuthenticationEntryPoint` / `JsonAccessDeniedHandler` — `GlobalExceptionHandler` never
  sees them. A `ForbiddenException` thrown by application code does go through
  `GlobalExceptionHandler`.

**Ownership.** `urls.owner_sub` and `url_file_batches.owner_sub` are nullable; **`NULL` means shared** —
readable by every authenticated caller, writable only by `ROLE_ADMIN`. The rules live in one place,
`security/UrlAccessPolicy`:

| Row | Non-admin read | Non-admin write | Admin |
|---|---|---|---|
| owned by caller | allow | allow | allow |
| shared (`NULL`) | allow | 403 | allow |
| owned by someone else | 404 | 404 | allow |

403 is used **only** where the caller may read the row but not write it. An unreadable row answers 404
so the API never confirms another user's id exists.

Two consequences worth knowing before changing this code:

- `getById` authorizes from a narrow `OwnerRef` projection and only then delegates to
  `service/UrlDetailsReader`, which holds the `@Cacheable("url_details")` fetch. They are separate
  beans on purpose: if the cache lookup and the ownership check shared a method, one user's warm cache
  entry would serve another user's request.
- De-dup in `create()` and in `UrlBatchItemWriter` is **scoped to the caller** — two users shortening
  the same target get two different short codes. Custom-alias uniqueness stays global (`short_code` is
  one namespace), so an alias held by another user or by a shared row is a 400 / FAILED row, never a
  reuse.

The bulk import runs on `AsyncConfig`'s `batchExecutor`, where `SecurityContextHolder` is empty, so
`BulkUrlServiceImpl.createBatch()` reads the owner on the request thread and passes it as the
`ownerSub` **job parameter**; the `@StepScope` writer resolves it with
`@Value("#{jobParameters['ownerSub']}")`.
```

- [ ] **Step 2: Extend the `### Configuration` section of `CLAUDE.md`**

Add one bullet:

```markdown
- **Auth:** `app.auth.*` — `issuer-uri`, `jwks-uri`, `client-id` (no defaults; the app will not start
  without `COGNITO_ISSUER_URI` / `COGNITO_JWKS_URI` / `COGNITO_CLIENT_ID`) and
  `cors.allowed-origins` (defaults to `http://localhost:3000`). Bound by `config/AuthProperties`.
```

- [ ] **Step 3: Update the required-env-vars line in `CLAUDE.md`**

In the `## Commands` section, the sentence listing required env vars currently ends with
`SHORTENER_SECRET_KEY`. Extend it:

```markdown
`AWS_ACCESS_KEY`, `AWS_SECRET_KEY`, `SHORTENER_SECRET_KEY`, `COGNITO_ISSUER_URI`,
`COGNITO_JWKS_URI`, `COGNITO_CLIENT_ID`; `REDIS_HOST`/`REDIS_PORT`/`REDIS_PASSWORD` default to
`localhost`/`6379`/empty and `CORS_ALLOWED_ORIGINS` defaults to `http://localhost:3000`.
```

- [ ] **Step 4: Update the schema-management paragraph in `CLAUDE.md`**

Append to the migration list: `` `V5` adds nullable `owner_sub` (plus an index) to `urls` and `url_file_batches`. ``

- [ ] **Step 5: Update `README.md`**

Add an **Authentication** section immediately before the API reference, and mark each documented
endpoint. The content to add:

```markdown
## Authentication

All `/api/v1/**` endpoints require a Cognito **access token**:

```
Authorization: Bearer <access_token>
```

`GET /{shortCode}` and `/actuator/health` are public. An ID token is rejected with 401 — the API
validates `token_use=access`.

Get a token for local testing (seeded users share the password `A123456`; `admin` is the only one in
the `admin` group):

```bash
aws cognito-idp initiate-auth --region ap-southeast-1 \
  --auth-flow USER_PASSWORD_AUTH \
  --client-id 5ifnsmuli4i766ch4398fbb7pg \
  --auth-parameters USERNAME=admin,PASSWORD=A123456
```

| Method | Path | Purpose |
|---|---|---|
| `GET` | `/api/v1/users/me` | `sub`, `username`, `groups`, `admin` from the token |

### Ownership

Every URL has an `ownerSub`. A URL created through the API belongs to its creator; the rows seeded by
migration `V4` have `ownerSub: null` and are **shared** — visible to everyone, modifiable only by an
admin.

- `GET /api/v1/urls` returns your own URLs plus shared ones. Admins see all.
- `GET/PUT/DELETE /api/v1/urls/{id}` on another user's URL returns **404** (never 403 — the API does
  not confirm the id exists).
- `PUT/DELETE` on a shared URL returns **403** unless you are an admin.
- Shortening a URL another user already shortened creates **your own** short code rather than
  returning theirs. Custom aliases remain globally unique, so an alias already taken returns **400**.
```

- [ ] **Step 6: Correct the three `README.md` sections that Phases 3 and 4 made inaccurate**

These are existing sections that now describe behaviour the code no longer has. Leaving them is worse
than having no docs, because they read as authoritative.

**6a. `### URL Endpoints` table (around line 85)** — add an access column:

```markdown
| Method | Path                          | Description                        | Access                          |
|--------|-------------------------------|------------------------------------|---------------------------------|
| POST   | `/api/v1/urls`                | Create a short URL                 | Bearer — owner stamped          |
| GET    | `/api/v1/urls`                | List URLs (paginated)              | Bearer — own + shared           |
| GET    | `/api/v1/urls/{id}`           | Get URL by ID                      | Bearer — own/shared, else 404   |
| PUT    | `/api/v1/urls/{id}`           | Update a URL                       | Bearer — own only; shared → 403 |
| DELETE | `/api/v1/urls/{id}`           | Delete a URL                       | Bearer — own only; shared → 403 |
| GET    | `/api/v1/urls/template`       | Download bulk import template      | Bearer                          |
```

Drop the `GET /api/v1/urls/redirect` row only if you confirm it no longer exists in
`UrlController`; the redirect lives on `RedirectController` at `GET /{shortCode}` and is public.
If in doubt, leave the row alone — correcting pre-existing staleness is not this task's job.

**6b. `### Upsert / deduplication logic (Writer)` case table (around line 176)** — replace with the
owner-aware rules:

```markdown
| Case | Condition | Action |
|------|-----------|--------|
| A    | Same `originalUrl`, no alias, **owned by the importer** | Reuse existing short code, write SUCCESS record |
| B    | Same `originalUrl` + same `customAlias`, **owned by the importer** | Reuse existing short code, write SUCCESS record |
| C    | Alias already taken — by a different `originalUrl`, **or by another owner, or by a shared row** | Write FAILED record: `Custom alias '…' is already in use` |
| D    | Brand new URL (no existing match for this owner) | Insert new `Url` row with `owner_sub`, generate short code, write SUCCESS record |
```

Add one sentence after the table: *De-duplication is scoped to the importer, so two users importing
the same target URL each get their own short code. Alias uniqueness stays global because `short_code`
is a single namespace.*

**6c. `### Flow 2 — Cache hit (getById)` diagram (around line 278)** — the authorization step now runs
before the cache. Replace the diagram body with:

```mermaid
sequenceDiagram
    participant Client
    participant Service as UrlServiceImpl
    participant Reader as UrlDetailsReader
    participant Redis
    participant DB as PostgreSQL

    Client->>Service: GET /api/v1/urls/42
    Service->>DB: SELECT id, owner_sub FROM urls WHERE id = 42
    DB-->>Service: OwnerRef(42, ownerSub)
    alt Not readable by caller
        Service-->>Client: 404
    else Readable
        Service->>Reader: findById(42)
        Reader->>Redis: GET url_details::42
        alt Cache hit
            Redis-->>Reader: UrlResponse (cached JSON)
        else Cache miss
            Redis-->>Reader: null
            Reader->>DB: SELECT * FROM urls WHERE id = 42
            DB-->>Reader: Url entity
            Reader->>Redis: SET url_details::42 = UrlResponse  TTL 24h
        end
        Reader-->>Service: UrlResponse
        Service-->>Client: 200 UrlResponse
    end
```

Add below it: *The ownership check deliberately sits outside the cached method. If it lived inside
`UrlDetailsReader.findById`, a cache hit would return the row without the check running.*

Finally, in `### Cache annotation summary`, change the `getById()` comment to
`// UrlDetailsReader.findById() — called only after UrlAccessPolicy allows the read`.

- [ ] **Step 7: Add the new environment variables to `README.md`**

In `### 3. Configure environment variables` (around line 43) and in `## Configuration Reference`
(around line 346), add `COGNITO_ISSUER_URI`, `COGNITO_JWKS_URI`, `COGNITO_CLIENT_ID` (all required, no
defaults) and `CORS_ALLOWED_ORIGINS` (defaults to `http://localhost:3000`), matching the existing
formatting of each section.

- [ ] **Step 8: Commit**

```bash
git add CLAUDE.md README.md
git commit -m "docs: document the Cognito resource server and url ownership rules"
```

---

## Task 6: Phase gate — verify the bulk path

Needs the `admin` and `user` access tokens again.

- [ ] **Step 1: Run the full suite**

Run: `.\mvnw -q test`
Expected: PASS.

- [ ] **Step 2: Start the application**

```powershell
docker-compose up -d
.\mvnw spring-boot:run
```

- [ ] **Step 3: Run an import as `user`**

Upload a small xlsx via `POST /api/v1/storage/presigned-url` (now requiring the token), then:

```powershell
curl.exe -s -X POST http://localhost:8080/api/v1/bulk `
  -H "Authorization: Bearer $userToken" -H "Content-Type: application/json" `
  -d '{\"objectUrl\":\"<key>\",\"fileName\":\"import.xlsx\"}'
```
Expected: `202` with a `batchId`.

- [ ] **Step 4: Confirm the imported rows carry the importer's sub**

```powershell
docker exec -it postgres_db psql -U postgres -d shorten_url -c "SELECT owner_sub, count(*) FROM urls GROUP BY owner_sub;"
```
Expected: a group for `user`'s `sub` covering the imported rows. If the imported rows show `owner_sub = NULL`, the job parameter name does not match — compare `BulkUrlServiceImpl`'s `.addString("ownerSub", ...)` with `UrlBatchJobConfig`'s `#{jobParameters['ownerSub']}`.

- [ ] **Step 5: Confirm the batch row is owned**

```powershell
docker exec -it postgres_db psql -U postgres -d shorten_url -c "SELECT id, owner_sub FROM url_file_batches ORDER BY created_at DESC LIMIT 3;"
```
Expected: the newest batch carries `user`'s `sub`.

- [ ] **Step 6: Confirm batch status is scoped**

```powershell
curl.exe -i -H "Authorization: Bearer $userToken"  http://localhost:8080/api/v1/bulk/<batchId>
curl.exe -i -H "Authorization: Bearer $adminToken" http://localhost:8080/api/v1/bulk/<batchId>
```
Expected: `200` for `user` (owner) and `200` for `admin`.

Then mint a token for `manager` and repeat:
```powershell
curl.exe -i -H "Authorization: Bearer $managerToken" http://localhost:8080/api/v1/bulk/<batchId>
```
Expected: `404`.

- [ ] **Step 7: Confirm the import did not absorb shared rows**

Re-run the same import as `admin` with the same file.
Expected: `admin`'s rows are **inserted fresh** (new short codes) rather than reusing `user`'s rows, and rows whose alias `user` already claimed come back FAILED with `Custom alias '…' is already in use`. Check via:

```powershell
curl.exe -s -H "Authorization: Bearer $adminToken" http://localhost:8080/api/v1/bulk/<newBatchId>
```

- [ ] **Step 8: Final review**

Run: `git log --oneline` and confirm every task landed as its own commit.

---

## Phase 4 exit criteria

- [ ] `.\mvnw test` passes.
- [ ] Imported URLs carry the importer's `sub` in `owner_sub`.
- [ ] `url_file_batches.owner_sub` is stamped on create.
- [ ] `GET /api/v1/bulk/{batchId}` returns 404 for a third party, 200 for the owner and for an admin.
- [ ] A batch never reuses another user's or a shared row; a taken alias comes back FAILED.
- [ ] `CLAUDE.md` documents the auth layer, the ownership table, the cache-split rationale, and the new env vars.
- [ ] `README.md` documents the bearer requirement, how to mint a token, and the ownership rules.

---

## Whole-feature verification

Cross-check against the spec's endpoint matrix one final time:

| Method | Path | Expected |
|---|---|---|
| `GET` | `/{shortCode}` | 200, no token |
| `GET` | `/actuator/health` | 200, no token |
| `GET` | `/api/v1/users/me` | 401 without token; 200 with |
| `POST` | `/api/v1/urls` | owner stamped |
| `GET` | `/api/v1/urls` | own + shared; admin sees all |
| `GET` | `/api/v1/urls/{id}` | own/shared 200; other's 404 |
| `PUT` `DELETE` | `/api/v1/urls/{id}` | own 200; shared 403; other's 404 |
| `GET` | `/api/v1/urls/template` | 401 without token |
| `POST` | `/api/v1/bulk` | 401 without token; owner stamped |
| `GET` | `/api/v1/bulk/{batchId}` | own/admin 200; third party 404 |
| `POST` | `/api/v1/storage/presigned-url` | 401 without token |
| `GET` | `/api/v1/storage/verify` | 401 without token |
| `GET` | `/anything/else` | 403 (`denyAll`) |
