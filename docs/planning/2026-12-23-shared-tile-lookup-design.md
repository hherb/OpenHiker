# Shared tile lookup: browse and download from tiles the device already has

Status: approved by the owner on 2026-12-24. Written 2026-12-23.

Builds on the parallel Android tile download (`mapConcurrently`, 18 request slots) on branch `perf/android-parallel-tile-download`, which is the first commit of the same pull request.

The Android part was built on 2026-12-24 with changes; `docs/TODO/Android/shared-tile-lookup.md` says what was built, including two things this design does not cover: the reload when the network returns and the online style generated in code (`TileServer.mapStyleJson`).

## Why

Tile servers answer slowly. OpenTopoMap took about 1.3 seconds per tile in a spot check on 2026-12-23. Today every app fetches a browse tile from the server even when the same tile sits in a downloaded region on the device, and a region download fetches tiles again that the user was looking at seconds earlier while choosing the region.

The owner asked for two things: online browsing reuses already downloaded tiles on all devices, and browsing and downloading share tiles.

## Goals

1. When the map is browsing an online source on Android, iOS or macOS, a tile that exists in a downloaded region of the same source is drawn from that region, with no network request.
2. A tile fetched while browsing is kept on disk and reused by a later region download of the same source.
3. A region download also reuses tiles from existing regions of the same source (overlapping regions).
4. Tiles served from the device are not slowed by the request rate limit. Only real network requests are.

## Non-goals

- watchOS. The watch never browses online; it only draws regions transferred to it.
- Changing which tile servers the apps use, or their concurrency limits.
- Pre-fetching tiles around the visible area.
- A user interface for managing the cache.
- The existing offline display paths (Android offline mode, `NavigationTileOverlay`, the two `MBTilesTileOverlay` classes). They keep working as they do. In particular `NavigationTileOverlay` on the iOS navigation screen keeps drawing every downloaded region over the online map whatever its source (author's call): while navigating, a map of the wrong style beats a blank one. The first anti-goal below binds the new lookup, not that overlay.
- The trail data and routing graph step that follows a tile download.

## Anti-goals

- Tiles from a different map source showing up inside the browse map (a patch of cycling map in the hiking map).
- More requests to the tile servers than today.
- Disk use that grows without limit.
- A failed or missing local read turning into a blank tile when the network could have supplied it.

## What existed before this work (2026-12-23)

| | Android | iOS and macOS |
|---|---|---|
| Browse | MapLibre raster source from `assets/styles/<server>.json`, three subdomain URLs, MapLibre's own 50 MB ambient cache | Plain `MKTileOverlay(urlTemplate:)` in `TrailMapView`, `MacTrailMapView`, `RoutePlanningMapView` (fallback) and `iOSNavigationView` (online overlay); system URL cache only |
| Download | `TileDownloadService` through the `@TileDownloadClient` OkHttp client, no cache | `TileDownloader` actor; reads and writes `Caches/TileCache/<server>/<z>/<x>/<y>.png` before going to the network |
| Region knows its source | No | Only indirectly: `attribution` in the MBTiles `metadata` table |

Server cache lifetimes seen on 2026-12-23: OpenTopoMap `max-age=604800` (7 days), CyclOSM `max-age=86400` (1 day).

`TileDownloader.swift` and `RegionStorage.swift` live under `OpenHiker iOS/` but are compiled into the macOS target too.

## Approaches considered

**A. One lookup at the point where the map asks for a tile (chosen).** Each app answers a tile request in a fixed order: downloaded regions of the same source, then a disk cache, then the network, which also fills the cache. The region download goes through the same lookup. This meets all four goals and sends fewer requests than today.

**B. Draw downloaded regions as an extra layer over the online map.** On Android that is one more raster source per region in the style; on Apple one more overlay. It is the smallest change and the map fills at once inside a region. But the online layer underneath still fetches every one of those tiles, so the servers see the same load and the user's data is spent for nothing, and it does nothing for goal 2 or 3.

**C. Only enlarge the HTTP caches.** A few lines per platform. Downloaded regions are still never used for browsing, and cached tiles expire after 1 to 7 days.

The owner described outcomes and left the method open, so A is the author's call: it is the only one that meets the request without raising server load.

## Design

### The lookup order

For a tile `(source, z, x, y)`:

1. **Downloaded regions.** Consider only regions whose source matches, whose zoom range includes `z` and whose bounds contain the tile. Ask each for the tile. First hit wins.
2. **Disk cache** shared by browsing and downloading.
3. **Network.** On success, store the tile in the disk cache.

A read error in step 1 or 2 is logged and treated as a miss, so the request falls through to the next step.

### Recording a region's source

A region must say which tile server it came from, or goal 1 breaks the first anti-goal.

- New key `tile_server` in the MBTiles `metadata` table, written when a region is downloaded. Values are the ids Android already uses: `opentopomap`, `cyclosm`, `osm`. The iOS `TileDownloader.TileServer` enum gains a property returning the same ids.
- The key lives in the file, so it travels with watch transfer, peer-to-peer transfer and cloud sync. No model or sync format changes.
- Files without the key (everything downloaded before this change): if `attribution` contains `OpenTopoMap` the source is `opentopomap`; if it contains `CyclOSM`, `cyclosm`; if there is another attribution, `osm`; if there is no attribution at all (all existing Android regions), assume `opentopomap`.

Author's call: assuming `opentopomap` for old Android regions. It is the default source, so it will usually be right. An old Android region that was downloaded from CyclOSM would show cycling tiles inside the hiking browse map until it is downloaded again.

### Android

- **MapLibre uses a client derived from the app's tile HTTP client.** `HttpRequestUtil.setOkHttpClient(client)` in `OpenHikerApp.initMapLibre` (the method exists in the bundled MapLibre 11.5.2). The browse client is built with `newBuilder()` from the tile client, so both share the cache, the interceptors and the connection pool, but it gets its own dispatcher with MapLibre's default limit of 20 requests per host (author's call), and MapLibre's 10 s connect and read timeouts instead of the download's 30 s and 60 s. Handing MapLibre the download client itself would cut browsing to 6 requests per host and make it queue behind a running download.
- **Browsing with the network off.** MapLibre holds its requests while Android reports no connectivity, in which case the interceptor never runs and region tiles do not appear. `OpenHikerApp.initMapLibre` therefore calls `MapLibre.setConnected(true)`, so requests always reach the interceptor.
- **Disk cache.** An OkHttp `Cache` in the app cache directory on the tile client, capped at 250 MB (author's call).
- **Local tile interceptor** (application interceptor on the tile client):
  1. Parse the request URL into `(server, z, x, y)` by matching the templates in `TileServer.ALL`. Requests that match none pass through untouched.
  2. Run step 1 of the lookup. On a hit, answer with a synthetic `200` carrying the PNG bytes.
  3. Otherwise rewrite the host to the subdomain `TileServer.buildTileUrl` picks for that tile, then proceed. MapLibre chooses subdomains its own way; without this rewrite the same tile would be cached under different URLs for browse and download and never be shared.
- **Cache lifetime.** A network interceptor sets `Cache-Control: max-age` to 30 days on tile responses that deliver or confirm a tile (200 and 304), and `no-store` on every other answer to a tile request (author's call). The servers ask for 1 to 7 days; trail maps change slowly, and a longer life means fewer requests to volunteer-run servers. When a tile has expired and the network request fails or the server answers with an error, the expired tile is used (retry the request with `CacheControl.FORCE_CACHE`).
- **Region tile lookup.** A singleton that keeps read-only `TileStore`s open for the current regions, follows `RegionRepository.regions` so new regions join and stores of regions no longer listed are closed, and reads each store's source as described above. The interceptor receives it as a plain function `(serverId, tile) -> ByteArray?` so the interceptor can be unit tested without SQLite.
- **`WritableTileStore.create`** takes the tile server id and writes `tile_server`.
- **Download rate limit (goal 4).** `TileDownloadService` already goes through the tile client, so it gains region and cache reuse for free. But `mapConcurrently` spaces every start 50 ms apart, which would hold a fully cached region to 20 tiles per second. The download must first try each tile locally without the limit and only send the misses through the rate-limited path. Built as a first pass with only-if-cached requests (`CacheControl.Builder().onlyIfCached()`), which OkHttp answers with `504` when the tile is not available locally or is older than 30 days. `FORCE_CACHE` would accept such an old tile.
- Parsing a tile URL back into server and coordinates is a pure function in the `core` module next to `buildTileUrl`.

### iOS and macOS

- **Disk cache.** The path scheme and read/write code now inside `TileDownloader.downloadTile` move into a small shared type, so the overlay and the downloader use the same files. The directory stays `Caches/TileCache/`.
- **Local tile source.** One type that performs steps 1 and 2 of the lookup for one tile server: it holds open `TileStore`s for the regions of that source from `RegionStorage`, and the disk cache. It also offers the "store this tile in the cache" half of step 3.
- **Caching overlay.** One `MKTileOverlay` subclass, compiled into the iOS and macOS targets, whose `loadTile(at:result:)` runs the full lookup off the main thread. It replaces every `MKTileOverlay(urlTemplate:)` listed in the table above. Its network requests carry the OpenHiker `User-Agent` (the plain overlay sends none of ours today, which the OSM tile policy asks for) and follow golden rule 7 on retries.
- **Map style to source.** The overlay is built from a tile server instead of a URL template string. iOS `MapViewStyle.defaultDownloadServer` already maps the browse styles to tile servers; macOS `MacMapViewStyle.defaultDownloadServer` does the same.
- **`TileDownloader`** uses the local tile source in place of its inline cache check, so a download also reuses overlapping regions. Local hits keep skipping the throttle, as cache hits do now. It writes `tile_server` into the metadata it already builds.
- **Region changes.** When `RegionStorage.regions` changes, the overlay's region list must follow: a new region becomes usable for browsing without restarting the app, and the store of a deleted region is closed. Both platforms delete the file before or as they publish the new list; that is safe, because an open SQLite file that is unlinked stays readable until closed.
- **Cache lifetime.** 30 days, as on Android. A cached file older than that counts as a miss, so the tile is fetched again and the file replaced; if the fetch fails, the old file is used.
- **Cache size.** `Caches/` is cleared by iOS under storage pressure but never by macOS, and browsing will now fill it faster. At app start, if the directory is over 250 MB, delete the least recently modified files until it is under. The choice of files to delete is a pure function.
- New Swift files must be added to `project.pbxproj` for the iOS and macOS targets, per the project rule.

## Testing

Unit tests, per platform, for the parts that carry logic:

- Tile URL parsing round-trips with `buildTileUrl` for every server, and rejects other URLs (Android `core`).
- Source of a region from its metadata: key present, each attribution fallback, nothing at all.
- The Android interceptor with a fake lookup: local hit returns the bytes and makes no network call; miss proceeds with the canonical subdomain; non-tile URL untouched; lookup error falls through to the network.
- The Apple local tile source against a temporary MBTiles file and cache directory: order region, cache, miss; wrong source is not used; tile outside bounds or zoom is not queried.
- Cache pruning picks the oldest files and stops once under the cap.
- Cache lifetime on both platforms: a fresh tile makes no request, an expired one is refetched, an expired one is still used when the fetch fails.

Checked by hand on a device or simulator: with the network off, a browse map shows tiles inside a downloaded region; after browsing an area, a download of it completes with few or no network requests.

## Documentation

- `docs/TODO/Android/shared-tile-lookup.md`, `docs/TODO/iOS/shared-tile-lookup.md` and `docs/TODO/macOS/shared-tile-lookup.md` are created when implementation starts and amended when each platform is done, per the project rule. watchOS gets none, for the reason under Non-goals.
- `docs/developer/QUICKSTART.md` and `QUICKSTART_ANDROID.md`: the tile download and map display sections.
- `CLAUDE.md`: the key data flow, if the lookup changes what it says.

## Order of work

1. The `tile_server` metadata key and the source-from-metadata rule on both code bases.
2. Android: client, cache, interceptor, region lookup, download first pass.
3. iOS and macOS: disk cache type, local tile source, overlay, downloader, pruning.

Each step can be its own pull request.

## Left to the builder

- Names and file placement of the new types.
- How the Apple overlay learns of region changes (rebuild the overlay, or let the local tile source observe `RegionStorage`).
- Retry counts and delays for the overlay's network fetch.
- Whether to remove an existing offline-only overlay that the new one makes redundant.

## Risks

- Old Android regions from CyclOSM will be treated as OpenTopoMap (see above).
- MapLibre's ambient cache still sits in front of the app's client, so a tile it holds never reaches the interceptor. That is harmless: the tile is already local. Not checked: whether MapLibre also stores the interceptor's synthetic responses in that cache, which would spend some of its 50 MB on tiles the device already has.
- A tile cached while browsing can be up to 30 days old when a download bakes it into a region. If the server fails during the download, the client's expired copy is used, so such a tile can be older still.
