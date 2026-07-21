# Plan: Change Redis Redirect Cache Key Format to `url:{shortCode}`

**Date**: 2026-07-21
**Status**: DONE
**Author**: Claude Code

**Completed**: 2026-07-21
**Summary of changes**: Modified `SHORT_URL_PREFIX` in `CacheKeyConstant.java` from `"short:url:"` to `"url:"`. No other files required changes — `UrlServiceImpl` already routes all redirect-cache key building through `shortUrlKey()`. Testing steps skipped per explicit user instruction.

---

## 1. Requirement Summary

The `url_redirect` cache region in `UrlServiceImpl` currently stores redirect cache entries under keys built by `CacheKeyConstant.shortUrlKey()`, which prefixes the short code with `short:url:` (e.g. `short:url:abc123`). The user wants this changed to the simpler format `url:{shortCode}` (e.g. `url:abc123`). All reads, writes, and deletes of this cache region must consistently use the new format so no stale or unreachable keys are produced.

## 2. Scope

### In Scope
- Change the Redis key prefix used for the manual `url_redirect` cache region (redirect GET, redirect miss NULL-sentinel SET, update/delete deletes) from `short:url:` to `url:`.
- Keep using the existing `CacheKeyConstant.shortUrlKey(String shortCode)` helper as the single place the format is defined, so `UrlServiceImpl` itself needs no code changes beyond the constant.
- Update the CLAUDE.md / doc references that mention the old key format, if any explicitly print the literal prefix.

### Out of Scope
- Changing the `url_details` `@Cacheable` region (numeric-id keyed, Spring-managed, unaffected by this rename).
- Any TTL, sentinel value, or fail-open error-handling behavior changes — those stay exactly as-is.
- Data migration of already-cached `short:url:*` keys in a running Redis instance (old keys simply expire naturally per their existing TTL; no code needs to delete them).

## 3. Technical Design

### Components to Modify

| Component | Location | Change Description |
|-----------|----------|--------------------|
| `CacheKeyConstant` | `src/main/java/com/hhh/url/shorter_url/util/CacheKeyConstant.java` | Change `SHORT_URL_PREFIX` value from `"short:url:"` to `"url:"`. No signature changes to `shortUrlKey()`. |

`UrlServiceImpl` requires **no changes** — `redirect()`, `update()`, and `delete()` already call `shortUrlKey(...)` exclusively (lines 135, 227, 229, 249) rather than hardcoding the prefix, so updating the constant is sufficient to change the effective key format everywhere it's used.

### Data Model Changes
None. This is a cache-key naming change only, not a schema or entity change.

### API Contract
No change. This is purely an internal cache-key format and is not observable via any API response.

### Key Decisions
- **Decision**: Modify only `CacheKeyConstant.SHORT_URL_PREFIX` rather than touching call sites in `UrlServiceImpl`.
  **Reason**: All three call sites (`redirect`, `update`, `delete`) already funnel through `shortUrlKey()`; grep confirms no other production code references `SHORT_URL_PREFIX` or a hardcoded `short:url:` string. Centralizing the format in one constant is already the existing pattern — just correcting its value.
  **Alternatives considered**: Inlining `"url:" + shortCode` at each call site — rejected, it would duplicate the format string three times and abandon the existing single-source-of-truth constant.
- **Decision**: Do not attempt to actively evict/rename existing `short:url:*` keys already in Redis.
  **Reason**: Redirect cache entries carry short, bounded TTLs (`NULL_TTL_MINUTES` = 5 min, `DEFAULT_TTL_HOURS` = 24h capped by `expiredAt`), and the fail-open design already tolerates cache misses. Old-format keys will simply age out; a one-off migration script is unnecessary complexity for a low-stakes cache region.
  **Alternatives considered**: A startup migration to rename/scan old keys — rejected as over-engineering for a self-expiring cache.

## 4. Implementation Steps

- [x] Step 1: In `CacheKeyConstant.java`, change `SHORT_URL_PREFIX` from `"short:url:"` to `"url:"`.
- [x] Step 2: Update the `CLAUDE.md` line describing the redirect cache key format, if it names the literal prefix (verified it only references `CacheKeyConstant.shortUrlKey()` generically — no edit needed).
- [ ] Step 3: Skipped per user instruction ("skip testing").
- [ ] Step 4: Skipped per user instruction ("skip testing").

## 5. Testing Strategy
- No new unit tests required — this is a constant-value change with no branching logic.
- If any existing test (unit or integration) hardcodes `short:url:`, update it to `url:` — current grep across `src/test` shows no such references.
- Manual smoke test: create a URL, hit the redirect endpoint, and inspect Redis (`redis-cli KEYS "url:*"`) to confirm the new key format is used, and that no `short:url:*` keys are newly created.

## 6. Risks & Open Questions
- **Risk**: Any Redis keys already cached under `short:url:*` become orphaned (unreachable by new lookups) until they expire. → **Mitigation**: TTLs are short-lived by design (max 24h), so this self-resolves; no action needed.
- **Open question**: None — the change is a single-constant edit with a fully centralized call pattern already in place.

## 7. Estimated Complexity
[x] Small (< 2h) / [ ] Medium (2–8h) / [ ] Large (> 8h)
