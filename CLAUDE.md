# CLAUDE.md

This file provides guidance to Claude Code (claude.ai/code) when working with code in this repository.

## Commands

```bash
./mvnw spring-boot:run       # Run the application
./mvnw clean package         # Build
./mvnw test                  # Run all tests
./mvnw test -Dtest=ClassName # Run a single test class
```

Requires PostgreSQL, Redis, and AWS S3 credentials. `docker-compose up -d` starts local `postgres` (port 5445→5432) and `redis` (port 6379) containers. Required env vars: `DB_URL`, `DB_USERNAME`, `DB_PASSWORD` (no defaults — app fails to start without them), `AWS_ACCESS_KEY`, `AWS_SECRET_KEY`, `SHORTENER_SECRET_KEY`; `REDIS_HOST`/`REDIS_PORT`/`REDIS_PASSWORD` default to `localhost`/`6379`/empty. See `application.yaml` for the full list.

## Architecture

Spring Boot 3.5 / Java 17 URL shortening service with AWS S3 integration, Redis caching, and Spring Batch bulk import.

**Main package:** `com.hhh.url.shorter_url`

### Layers

- **controller/** — REST endpoints. `UrlController` handles URL CRUD and redirect. `ObjectStorageController` handles S3 presigned URL generation and object verification. `BulkController` handles Excel bulk import.
- **service/impl/** — Business logic. `UrlServiceImpl` manages URL creation/redirect/caching; `ObjectStorageServiceImpl` wraps AWS SDK v3 S3 operations; `BulkUrlServiceImpl` creates batch records and launches Spring Batch jobs.
- **batch/** — Spring Batch pipeline (`UrlExcelItemReader` → `UrlBatchItemProcessor` → `UrlBatchItemWriter`) configured in `batch/config/UrlBatchJobConfig`. Jobs run asynchronously via `AsyncConfig`'s `batchExecutor` thread pool (core=2, max=5).
- **model/** — JPA entities. `Url` is the core entity (fields: `shortCode`, `domain`, `originalUrl`, `expiredAt`, `customAlias`, `description`, `tags`). `UrlFileBatches` / `UrlFileBatchRecords` track batch job state.
- **dto/** — Request/response objects. `UrlRequest` validates input; `UrlResponse` is the standard output; `BulkUploadResponse` returns the `batchId`; `BatchStatusResponse` returns job progress; `dto/cache/UrlCacheEntry` is the Redis-cached shape for redirects.
- **mapper/** — MapStruct mappers (`UrlMapper`) for entity↔DTO conversion.
- **exception/** — `GlobalExceptionHandler` (@RestControllerAdvice) catches `ResourceNotFoundException` (404), `BadRequestException` (400), and `UrlExpiredException` (410 Gone). `UrlExpiredException` is thrown when a URL exists but its `expiredAt` is in the past.
- **common/** — `ApiResponse<T>` wraps all API responses uniformly; `AuditConfig` enables JPA auditing.
- **util/** — `Base62Code`/`Base62Service` for short-code generation; `CacheKeyConstant` holds Redis key-building and TTL/sentinel constants.

### Key flows

**URL shortening:** `POST /api/v1/urls` → `UrlServiceImpl.create()` → if `originalUrl` (+ `customAlias` when given) already has a matching row, reuses it instead of inserting a duplicate; otherwise inserts, then if `customAlias` provided sets it as `shortCode` (skips Base62), else generates a Base62 short code from the DB-assigned `id` via `Base62Service` → stores with 5-day expiry → returns `UrlResponse`. Duplicate `customAlias` raises `BadRequestException` (400) via `DataIntegrityViolationException` catch.

**Redirect:** `GET /api/v1/urls/redirect?shortCode=xxx` → check Redis first (see Caching below) → on miss, lookup by short code in Postgres → check `expiredAt` (throws `UrlExpiredException` 410 if past) → cache and return the original URL.

**Bulk import:** `POST /api/v1/bulk` (body: `ImportFileRequest` with `objectUrl` + `fileName`) → `BulkUrlServiceImpl.createBatch()` → verifies the S3 object exists → saves a `UrlFileBatches` record (PENDING) → launches `urlImportJob` asynchronously with `objectStoragePath` and `batchId` job parameters. Poll status via `GET /api/v1/bulk/{batchId}`. Batch step is fault-tolerant (`faultTolerant().skip(Exception.class)`): bad rows are skipped up to `app.batch.skip-limit` (default 1000); chunk size defaults to 100. The writer bulk-classifies each chunk into reuse-existing / alias-conflict / new-insert cases (same de-dup rules as `create()`) and does 4 batch DB operations per chunk rather than per row — see `UrlBatchItemWriter` for the exact case table.

**S3 / template:** On `ApplicationReadyEvent`, `UrlServiceImpl` checks if the template file (`classpath:/static/import_sample.xlsx`) exists in S3 and uploads or updates it if the SHA-256 hash differs. The template download endpoint (`GET /api/v1/urls/template`) returns a presigned GET URL valid for 15 minutes.

**Redis caching (fail-open):** Two independent cache regions, both in `UrlServiceImpl`:
- `url_redirect` is populated/read **manually** via `RedisTemplate` (not `@Cacheable`) so that not-found lookups can also be cached — a `NULL_SENTINEL` value is written on a DB miss with a short TTL (`NULL_TTL_MINUTES`), while a real hit is cached as a `UrlCacheEntry` with a TTL capped by `DEFAULT_TTL_HOURS` and clamped to the URL's own `expiredAt` (see `computeTtl`). Keys are built with `CacheKeyConstant.shortUrlKey()`.
- `url_details` (keyed by numeric id) uses standard `@Cacheable`/`@CacheEvict` annotations on `getById()`/`update()`/`delete()`.
- Every manual `redisTemplate` call (`redirect()`'s get/set, `update()`/`delete()`'s delete) is wrapped in try/catch that logs a WARN and falls through to Postgres — Redis is a best-effort optimization, never a hard dependency for reads or writes. When touching this code, preserve that fail-open behavior; a design note for it lives in `docs/superpowers/specs/2026-04-21-redis-fallback-design.md`.

### Configuration

- **Database:** `spring.datasource.*` in `application.yaml` (PostgreSQL, Liquibase migrations in `src/main/resources/db/changelog/`). `DB_URL`/`DB_USERNAME` have no defaults — set them or the app won't start.
- **Redis:** `spring.data.redis.*` — host/port/password plus `connect-timeout`/`timeout` (both 500ms, fast-fail if Redis is down). `cache.ttl-hours` (default 24) drives the `@Cacheable` region's default TTL via `RedisConfig`.
- **AWS S3:** `aws.s3.*` — bucket, region, access/secret keys. Keys default to hardcoded values in `application.yaml`; override with `AWS_ACCESS_KEY` / `AWS_SECRET_KEY` env vars.
- **Batch tuning:** `app.batch.chunk-size` (default 100) and `app.batch.skip-limit` (default 1000) control the Spring Batch step behavior.
- **Health:** `/actuator/health` includes a custom `S3HealthIndicator` that probes bucket connectivity.

### Schema management

Liquibase is used (`ddl-auto: validate`). `application.yaml` points at `db/changelog/db-changelog.xml`, which includes `baseline-master.xml`, which in turn includes the versioned SQL files in order. Migration files live in `src/main/resources/db/changelog/`. Migrations: `V1` creates the `urls` table; `V2` creates the batch tables (`url_file_batches`, `url_file_batch_records`); `V3` adds `custom_alias` (unique), `description`, and `tags` columns to `urls`; `V4` seeds ~40 example records (moved out of `V1` — add new seed data as new changesets, don't edit already-applied ones).

### Rule entity
- **Short Code**: Generated via Base62 encoding of the id. When `customAlias` is provided on create/update, it is stored directly as `shortCode` and Base62 generation is skipped.
- **Custom Alias**: Optional user-defined string (`^[a-zA-Z0-9-]{1,100}$`), unique constraint on DB. Stored in both `customAlias` and `shortCode` columns.
- **Priority**: Redirect resolves purely by `shortCode`; no secondary alias lookup needed.
- **Expiry**: `redirect()` checks `expiredAt < now()` and throws `UrlExpiredException` (410 Gone) for expired links.

### Docs

`README.md` has the full API reference and request/response shapes. `docs/superpowers/` holds design docs and implementation plans for in-progress features (e.g. the Redis fallback work referenced above) — check there for the rationale behind non-obvious changes before assuming code is unfinished or wrong.
