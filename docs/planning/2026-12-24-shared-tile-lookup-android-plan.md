# Shared Tile Lookup (Android) Implementation Plan

> Carried out on 2026-12-24 with changes. The steps below are the plan as written, not a record: see `docs/TODO/Android/shared-tile-lookup.md` for what was built.

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** On Android, a browse or download tile request is answered from a downloaded region or a shared disk cache before it goes to the network.

**Architecture:** One OkHttp tile client carries a local-tile interceptor and a disk cache. MapLibre is given a client derived from it, so browsing and downloading share the cache and the region lookup. The download tries every tile locally first and sends only the misses through the rate-limited path.

**Tech Stack:** Kotlin, OkHttp 4.12, MapLibre Native Android 11.5.2, Hilt, JUnit 4, MockWebServer (new, test only).

**Spec:** `docs/planning/2026-12-23-shared-tile-lookup-design.md`. This plan covers its Android part and the Android half of "Recording a region's source". iOS and macOS get their own plan.

## Global Constraints

- Base branch: `perf/android-parallel-tile-download` (PR #118), or `main` once that is merged. Work on a new branch `feat/android-shared-tile-lookup`.
- Lookup order: downloaded regions of the same source, then disk cache, then network. A read error in a local step is logged and treated as a miss.
- MBTiles metadata key `tile_server`, values `opentopomap`, `cyclosm`, `osm` (the existing `TileServer.id` values).
- Files without the key: `attribution` contains `OpenTopoMap` → `opentopomap`; contains `CyclOSM` → `cyclosm`; any other attribution → `osm`; no attribution → `opentopomap`.
- Disk cache: 250 MB. Cache lifetime: 30 days. Browse client: 20 requests per host. Download client stays at 18 total, 6 per host.
- An Android SQLite transaction must never stay open across a coroutine suspension.
- Project golden rules (`docs/llm/general_golden_rules.md`): KDoc on every function and class, no magic numbers, unit tests for public functions, errors logged.
- Run from `OpenHikerAndroid/`. Never hide a test command's exit code. Full gate: `./gradlew test --continue :app:lintDebug`.

## Review Focus

1. A non-200 tile response (404, 429, 500) must not be cached for 30 days; the next request for that tile goes to the server again. Test in Task 3.
2. An empty (zero-byte) tile in a region is a miss, not a blank tile. Test in Task 2.
3. A region whose file is missing or will not open is skipped and not retried on every tile; browsing continues from the cache and network. Test in Task 2.
4. A URL that only resembles a tile URL (query string, `@2x`, non-numeric part, other host) passes through untouched. Tests in Tasks 1 and 3.
5. A tile on the edge row or column of a region's range is served; one row outside is not queried. Test in Task 1.

---

### Task 1: Pure rules in `core`

**Files:**
- Modify: `core/src/main/kotlin/com/openhiker/core/model/TileServer.kt` (companion object)
- Modify: `core/src/main/kotlin/com/openhiker/core/model/Region.kt` (`RegionMetadata`)
- Modify: `core/src/main/kotlin/com/openhiker/core/formats/MbTilesSchema.kt` (metadata keys)
- Test: `core/src/test/kotlin/com/openhiker/core/model/TileServerUrlTest.kt`, `core/src/test/kotlin/com/openhiker/core/model/RegionMayContainTest.kt`
- Create: `docs/TODO/Android/shared-tile-lookup.md`, `docs/TODO/iOS/shared-tile-lookup.md`, `docs/TODO/macOS/shared-tile-lookup.md`

**Interfaces:**
- Produces:
  - `TileServer.parseTileUrl(url: String, servers: List<TileServer> = ALL): Pair<TileServer, TileCoordinate>?` (companion)
  - `TileServer.idFromMetadata(tileServerId: String?, attribution: String?): String` (companion)
  - `RegionMetadata.mayContain(tile: TileCoordinate): Boolean`
  - `MbTilesSchema.META_KEY_TILE_SERVER = "tile_server"`, `MbTilesSchema.META_KEY_ATTRIBUTION = "attribution"`

- [ ] **Step 1: Create the branch and the three TODO notes, commit them with the spec and this plan**

Each note follows the layout of `docs/TODO/Android/sync-error-reporting.md` (title, Context, what is to be built), wrapped at 110 columns, and points to the spec. The iOS and macOS notes say "not started; separate plan".

```bash
git checkout -b feat/android-shared-tile-lookup
git add ../docs/planning/2026-12-23-shared-tile-lookup-design.md ../docs/planning/2026-12-24-shared-tile-lookup-android-plan.md ../docs/TODO
git commit -m "Docs: shared tile lookup design, Android plan, platform TODO notes"
```

- [ ] **Step 2: Write the failing tests**

`TileServerUrlTest`:

```kotlin
private val tile = TileCoordinate(x = 17421, y = 11489, z = 15)

@Test fun `parse reverses build for every server`() {
    for (server in TileServer.ALL) {
        assertEquals(server to tile, TileServer.parseTileUrl(server.buildTileUrl(tile.x, tile.y, tile.z)))
    }
}
@Test fun `any subdomain of a server is recognised`() {
    assertEquals(
        TileServer.OPEN_TOPO_MAP to tile,
        TileServer.parseTileUrl("https://b.tile.opentopomap.org/15/17421/11489.png")
    )
}
@Test fun `urls that only resemble a tile url are rejected`() {
    listOf(
        "https://example.com/15/17421/11489.png",
        "https://a.tile.opentopomap.org/15/17421/11489.png?v=2",
        "https://a.tile.opentopomap.org/15/17421/11489@2x.png",
        "https://a.tile.opentopomap.org/15/17421/abc.png",
        "http://a.tile.opentopomap.org/15/17421/11489.png"
    ).forEach { assertNull(it, TileServer.parseTileUrl(it)) }
}
@Test fun `only the given servers are matched`() {
    val local = TileServer("t", "T", "http://localhost:8080/{z}/{x}/{y}.png", emptyList(), "")
    assertEquals(local to tile, TileServer.parseTileUrl("http://localhost:8080/15/17421/11489.png", listOf(local)))
    assertNull(TileServer.parseTileUrl("http://localhost:8080/15/17421/11489.png"))
}
@Test fun `server id comes from the key, then the attribution, then the default`() {
    assertEquals("cyclosm", TileServer.idFromMetadata("cyclosm", "© OpenTopoMap"))
    assertEquals("opentopomap", TileServer.idFromMetadata(null, "© OpenStreetMap contributors, SRTM | © OpenTopoMap (CC-BY-SA)"))
    assertEquals("cyclosm", TileServer.idFromMetadata(null, "© OpenStreetMap contributors, CyclOSM"))
    assertEquals("osm", TileServer.idFromMetadata(null, "© OpenStreetMap contributors"))
    assertEquals("opentopomap", TileServer.idFromMetadata(null, null))
}
```

`RegionMayContainTest`, with `region = RegionMetadata(id = "r", name = "r", boundingBox = BoundingBox(north = 47.3, south = 47.2, east = 11.5, west = 11.3), minZoom = 12, maxZoom = 15, tileCount = 0)` and `range = TileRange.fromBoundingBox(region.boundingBox, 14)`:

```kotlin
@Test fun `corner tiles of the range are contained`() {
    assertTrue(region.mayContain(TileCoordinate(range.minX, range.minY, 14)))
    assertTrue(region.mayContain(TileCoordinate(range.maxX, range.maxY, 14)))
}
@Test fun `a tile one column or row outside is not contained`() {
    assertFalse(region.mayContain(TileCoordinate(range.minX - 1, range.minY, 14)))
    assertFalse(region.mayContain(TileCoordinate(range.maxX, range.maxY + 1, 14)))
}
@Test fun `zoom levels outside the region are not contained`() {
    assertFalse(region.mayContain(TileCoordinate.fromLatLon(47.25, 11.4, 11)))
    assertFalse(region.mayContain(TileCoordinate.fromLatLon(47.25, 11.4, 16)))
}
```

- [ ] **Step 3: Run them and see them fail to compile**

Run: `./gradlew :core:test --tests '*TileServerUrlTest*' --tests '*RegionMayContainTest*'`
Expected: FAIL, unresolved `parseTileUrl`, `idFromMetadata`, `mayContain`.

- [ ] **Step 4: Implement the three functions and the two constants**

`parseTileUrl` turns each server's `urlTemplate` into an anchored regex (`{s}` → one of that server's subdomains, `{z}` `{x}` `{y}` → digits, everything else quoted) and returns the first full match. `mayContain` is the zoom check plus `TileRange.fromBoundingBox(boundingBox, tile.z).contains(tile)`.

- [ ] **Step 5: Run the tests and the whole core suite**

Run: `./gradlew :core:test`
Expected: PASS.

- [ ] **Step 6: Commit**

```bash
git add core
git commit -m "Android core: parse tile URLs, derive a region's tile server, region tile containment"
```

---

### Task 2: Regions record their source and answer tile lookups

**Files:**
- Create: `app/src/main/java/com/openhiker/android/data/db/tiles/RegionTileLookup.kt`
- Modify: `app/src/main/java/com/openhiker/android/data/db/tiles/TileStore.kt` (`MbTilesMetadata`, `loadMetadata`)
- Modify: `app/src/main/java/com/openhiker/android/data/db/tiles/WritableTileStore.kt` (`create`)
- Modify: `app/src/main/java/com/openhiker/android/service/download/TileDownloadService.kt` (the `store.create` call)
- Test: `app/src/test/java/com/openhiker/android/data/db/tiles/RegionTileLookupTest.kt`

**Interfaces:**
- Consumes: Task 1's `idFromMetadata`, `mayContain`, `META_KEY_TILE_SERVER`, `META_KEY_ATTRIBUTION`.
- Produces:
  - `MbTilesMetadata.tileServerId: String` (default `TileServer.OPEN_TOPO_MAP.id`), filled by `idFromMetadata` in `loadMetadata`
  - `WritableTileStore.create(name: String, bounds: BoundingBox, minZoom: Int, maxZoom: Int, tileServerId: String)`, which also writes `tile_server`
  - `class OpenRegion(val tileServerId: String, val read: (TileCoordinate) -> ByteArray?, val close: () -> Unit)`
  - `class RegionTileLookup(regions: () -> List<RegionMetadata>, open: (RegionMetadata) -> OpenRegion?)` with `fun tile(serverId: String, tile: TileCoordinate): ByteArray?`
  - `fun openRegionStore(mbtilesPath: String): OpenRegion?` in the same file: opens a `TileStore`, maps `TileNotFound` to `null`, logs and returns `null` if the file will not open

- [ ] **Step 1: Write the failing test**

`RegionTileLookupTest` uses fakes only. Helper: `region(id, minZoom = 12, maxZoom = 15)` with the Task 1 bounding box, `inside = TileCoordinate.fromLatLon(47.25, 11.4, 14)`, a mutable `regions` list, a `reads` list recording `regionId`, a `closed` list, and `open = { r -> OpenRegion(sources[r.id]!!, { reads += r.id; tiles[r.id] }, { closed += r.id }) }`.

```kotlin
@Test fun `a matching region supplies the tile`()                 // tiles["a"] = bytes → returns bytes
@Test fun `a region of another source is not read`()              // sources["a"] = "cyclosm", ask "opentopomap" → null, reads empty
@Test fun `a tile outside the region is not read`()               // z = 16 → null, reads empty
@Test fun `an empty tile is a miss`()                             // tiles["a"] = ByteArray(0) → null
@Test fun `a read that throws is a miss and later regions are still tried`()  // "a" throws, "b" has bytes → bytes
@Test fun `a region that cannot be opened is skipped and opened only once`()  // open returns null; two lookups → open called once
@Test fun `a region added later is used`()                        // first lookup null; add region; second lookup → bytes
@Test fun `a removed region is closed and no longer read`()       // lookup, remove region, lookup → closed == ["a"], reads.size == 1
```

- [ ] **Step 2: Run it and see it fail to compile**

Run: `./gradlew :app:testDebugUnitTest --tests '*RegionTileLookupTest*'`
Expected: FAIL, unresolved `RegionTileLookup`.

- [ ] **Step 3: Implement `RegionTileLookup`, `OpenRegion`, `openRegionStore`**

`tile()` is `@Synchronized`. On each call it compares `regions()` with the list it saw last; when it differs it closes the stores of regions that left and forgets failed opens. Stores are opened lazily, on the first lookup that passes `mayContain`, and a failed open is remembered as failed until the region list changes.

- [ ] **Step 4: Metadata: `tileServerId` on read, `tile_server` on write, pass `tileServer.id` from `TileDownloadService`**

- [ ] **Step 5: Run the app unit tests**

Run: `./gradlew :app:testDebugUnitTest`
Expected: PASS.

- [ ] **Step 6: Commit**

```bash
git add app
git commit -m "Android: regions record their tile server and answer tile lookups"
```

---

### Task 3: The tile HTTP client serves local tiles and caches the rest

**Files:**
- Create: `app/src/main/java/com/openhiker/android/service/map/LocalTileInterceptor.kt`
- Modify: `app/src/main/java/com/openhiker/android/di/NetworkModule.kt`
- Modify: `app/src/main/java/com/openhiker/android/OpenHikerApp.kt` (`initMapLibre`)
- Modify: `gradle/libs.versions.toml`, `app/build.gradle.kts` (add `testImplementation` `com.squareup.okhttp3:mockwebserver`, `version.ref = "okhttp"`)
- Test: `app/src/test/java/com/openhiker/android/service/map/LocalTileInterceptorTest.kt`, `app/src/test/java/com/openhiker/android/di/TileHttpClientTest.kt`

**Interfaces:**
- Consumes: `TileServer.parseTileUrl`, `RegionTileLookup`, `openRegionStore`.
- Produces:
  - `class LocalTileInterceptor(localTile: (serverId: String, tile: TileCoordinate) -> ByteArray?, servers: List<TileServer> = TileServer.ALL) : Interceptor`
  - `internal fun buildTileClient(cacheDir: File, maxRequests: Int, maxRequestsPerHost: Int, localTile: (String, TileCoordinate) -> ByteArray?, servers: List<TileServer> = TileServer.ALL): OkHttpClient` in `NetworkModule.kt`
  - Qualifier `@TileBrowseClient` and its provider
  - Constants in `NetworkModule.kt`: `TILE_CACHE_DIR = "tile_http_cache"`, `TILE_CACHE_MAX_BYTES = 250L * 1024 * 1024`, `TILE_CACHE_MAX_AGE_DAYS = 30`, `BROWSE_MAX_REQUESTS_PER_HOST = 20`

- [ ] **Step 1: Write the failing interceptor test**

`LocalTileInterceptorTest` builds `OkHttpClient.Builder().addInterceptor(LocalTileInterceptor(lookup)).addInterceptor(terminal).build()`, where `terminal` records the URL it sees and returns a canned `200` with body `"net"`. No network is touched.

```kotlin
@Test fun `a local tile is returned without going downstream`()
// lookup returns "local" bytes for ("opentopomap", tile) → body "local", code 200, content type image/png, terminal not called
@Test fun `a miss goes downstream on the tile's canonical subdomain`()
// request https://a.tile.opentopomap.org/15/17421/11489.png → terminal sees https://c.tile.opentopomap.org/15/17421/11489.png
@Test fun `a url that is not a tile passes through untouched`()
// https://example.com/15/17421/11489.png and ...11489.png?v=2 → terminal sees the same URL, lookup not called
@Test fun `a lookup that throws falls through to the network`()
// lookup throws IllegalStateException → body "net"
@Test fun `a network failure falls back to a cache-only retry`()
// terminal throws IOException unless the request has only-if-cached → second request seen has cacheControl.onlyIfCached, body returned
@Test fun `a network failure with nothing cached rethrows the original error`()
// terminal throws IOException("down") first, returns 504 for only-if-cached → IOException("down")
```

- [ ] **Step 2: Run it and see it fail to compile**

Run: `./gradlew :app:testDebugUnitTest --tests '*LocalTileInterceptorTest*'`
Expected: FAIL, unresolved `LocalTileInterceptor`.

- [ ] **Step 3: Implement `LocalTileInterceptor`**

The local answer is a synthetic `Response` (`Protocol.HTTP_1_1`, `200`, body `image/png`), no cache headers. The cache-only retry uses `CacheControl.FORCE_CACHE`; a `504` from it is closed and the original `IOException` rethrown.

- [ ] **Step 4: Run the interceptor test**

Expected: PASS.

- [ ] **Step 5: Write the failing client test**

`TileHttpClientTest` uses `MockWebServer`, a `TemporaryFolder` cache directory, a test server `TileServer("t", "T", server.url("/").toString() + "{z}/{x}/{y}.png", emptyList(), "")` and `buildTileClient(cacheDir, 18, 6, localTile = { _, _ -> null }, servers = listOf(testServer))`. Tile responses carry `Cache-Control: max-age=60`.

```kotlin
@Test fun `a fresh tile is served from the cache`()
// two GETs → server.requestCount == 1
@Test fun `the server's short lifetime is extended to 30 days`()
// response header Date = now - 2 days, max-age=60 → second GET still makes no request
@Test fun `a tile older than 30 days is fetched again`()
// response header Date = now - 31 days → second GET → requestCount == 2
@Test fun `an expired tile is still used when the server is down`()
// Date = now - 31 days, then server.shutdown() → second GET returns the first body
@Test fun `an error response is not cached`()
// 404 then 200 → second GET returns 200, requestCount == 2
@Test fun `an only-if-cached request misses with 504 and hits after a fetch`()
// CacheControl.Builder().onlyIfCached().build(): 504 before any fetch; after a normal GET → 200 and requestCount == 1
@Test fun `a local tile needs no server`()
// localTile returns bytes → body is those bytes, requestCount == 0
```

- [ ] **Step 6: Run it and see it fail to compile**

Run: `./gradlew :app:testDebugUnitTest --tests '*TileHttpClientTest*'`
Expected: FAIL, unresolved `buildTileClient`.

- [ ] **Step 7: Implement `buildTileClient` and rewire the providers**

`buildTileClient` = the existing tile client (dispatcher limits, timeouts, `User-Agent` interceptor) plus `Cache(cacheDir, TILE_CACHE_MAX_BYTES)`, `LocalTileInterceptor`, and a network interceptor that replaces `Cache-Control` with `max-age=<30 days in seconds>` on `200` responses only.

Providers:
- `provideRegionTileLookup(regionRepository: RegionRepository): RegionTileLookup` (`@Singleton`), built from `{ regionRepository.regions.value }` and `{ openRegionStore(regionRepository.mbtilesPath(it.id)) }`.
- `provideTileDownloadClient(@ApplicationContext context, lookup)` calls `buildTileClient(File(context.cacheDir, TILE_CACHE_DIR), TILE_MAX_REQUESTS, TILE_MAX_REQUESTS_PER_HOST, lookup::tile)`.
- `@TileBrowseClient provideTileBrowseClient(@TileDownloadClient client)` returns `client.newBuilder().dispatcher(Dispatcher().apply { maxRequestsPerHost = BROWSE_MAX_REQUESTS_PER_HOST }).build()`.

`OpenHikerApp` injects `@TileBrowseClient` and calls `HttpRequestUtil.setOkHttpClient(it)` in `initMapLibre` before the first map is created.

- [ ] **Step 8: Run the app unit tests and lint**

Run: `./gradlew :app:testDebugUnitTest :app:lintDebug`
Expected: PASS.

- [ ] **Step 9: Commit**

```bash
git add app gradle
git commit -m "Android: tile client serves downloaded regions and a shared disk cache to browse and download"
```

---

### Task 4: The download takes local tiles first, without the rate limit

**Files:**
- Modify: `app/src/main/java/com/openhiker/android/service/download/TileDownloadService.kt`
- Test: none new. `TileDownloadService` needs Android SQLite and is not covered by JVM tests; the only-if-cached behaviour it relies on is pinned by `TileHttpClientTest` in Task 3, and Task 5 checks it by hand.

**Interfaces:**
- Consumes: the tile client from Task 3 (an only-if-cached request returns the tile or `504`).

- [ ] **Step 1: Add the local pass in `downloadRegion`**

Before `mapConcurrently`: for each tile, `ensureActive()`, then request it with `CacheControl.Builder().onlyIfCached().build()` (not `FORCE_CACHE`, so a tile older than 30 days counts as a miss and is fetched fresh). A `200` goes to the same batch-and-progress code the network pass uses; anything else puts the tile on a `misses` list. `mapConcurrently` then runs over `misses` only. The batch write stays one `insertTiles` call per 150 tiles with no suspension inside.

- [ ] **Step 2: Update the class KDoc and `docs/developer/QUICKSTART_ANDROID.md`** (data flow step 1, "Tile download rate limiting", and the MapLibre notes: shared cache, region reuse, browse client)

- [ ] **Step 3: Run the full gate**

Run: `./gradlew test --continue :app:lintDebug`
Expected: PASS.

- [ ] **Step 4: Commit**

```bash
git add app ../docs/developer/QUICKSTART_ANDROID.md
git commit -m "Android: region download reuses local tiles before the rate-limited network pass"
```

---

### Task 5: Check on an emulator or device, settle the offline question, close the docs

**Files:**
- Modify (only if the check in Step 2 fails): `app/src/main/java/com/openhiker/android/OpenHikerApp.kt`
- Modify: `docs/TODO/Android/shared-tile-lookup.md`

- [ ] **Step 1: Region tiles show while browsing online**

Install a debug build. Download a small region (zoom 12 to 16) while looking at it at zoom 12 or 13 only. Tap "switch to online mode". Zoom to 16 inside the region.
Expected: tiles appear at once, visibly faster than at zoom 16 just outside the region. Step 2 is the proof that no request was needed.

- [ ] **Step 2: Region tiles show with the network off**

Turn on airplane mode, restart the app, stay in online mode, pan to a part of the region not viewed in Step 1.
Expected: tiles appear. If they do not, MapLibre is holding requests while offline: add `MapLibre.setConnected(true)` after `MapLibre.getInstance(this)` in `initMapLibre`, with a comment saying why, and repeat this step. Record in the TODO note which of the two happened.

- [ ] **Step 3: A browsed area downloads without the network pass**

With the network on, browse an area outside any region at zooms 13 to 15 until every tile has drawn. Download that area at zooms 13 to 15.
Expected: the tile phase finishes in a few seconds, far faster than the rate limit of 20 tiles per second would allow for the tile count shown.

- [ ] **Step 4: Amend `docs/TODO/Android/shared-tile-lookup.md`** to "done", with what was built, the outcome of Step 2, and anything left open.

- [ ] **Step 5: Run the full gate once more and commit**

Run: `./gradlew test --continue :app:lintDebug`
Expected: PASS.

```bash
git add -A app ../docs
git commit -m "Android: shared tile lookup checked on device, docs closed"
```

If no emulator or device is available, stop after Task 4, say so, and leave Steps 1 to 3 open in the TODO note.
