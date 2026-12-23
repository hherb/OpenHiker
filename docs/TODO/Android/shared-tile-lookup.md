# Shared Tile Lookup — Android

Status: done on branch `feat/android-shared-tile-lookup` (2026-12-24). Design:
`docs/planning/2026-12-23-shared-tile-lookup-design.md`. Plan:
`docs/planning/2026-12-24-shared-tile-lookup-android-plan.md`. Apple counterparts, not started:
`docs/TODO/iOS/shared-tile-lookup.md` and `docs/TODO/macOS/shared-tile-lookup.md`.

## Context

Tile servers take about a second per tile. The map fetched every browse tile from the server even when the
same tile was in a downloaded region, and a region download fetched tiles again that the user had just
looked at while choosing the region.

## What was built

- A tile request is answered in a fixed order: downloaded regions of the same map source
  (`RegionTileLookup`), then a 250 MB disk cache shared by browsing and downloading, then the network, which
  also fills the cache. `LocalTileInterceptor` and `buildTileClient` (`NetworkModule`) carry this.
- New downloads record their map source in the MBTiles `metadata` table under `tile_server`. Regions without
  the key are read by their `attribution`, and as OpenTopoMap when they have none.
- MapLibre is given a client derived from the tile HTTP client (`HttpRequestUtil.setOkHttpClient` in
  `OpenHikerApp`), so browsing shares the lookup and the cache.
- Cached tiles are kept 30 days whatever the server asks for, an expired tile is still used when the network
  fails, and error responses are never cached.
- The region download takes local tiles first, without the request rate limit.

## Checked on an emulator (Medium Phone, API 36.1), 2026-12-24

- Browse tiles go through the app's client: the tile cache filled with tiles stored for 30 days, each on the
  subdomain `TileServer.buildTileUrl` picks.
- A downloaded region carries `tile_server=opentopomap`.
- With airplane mode on and both the tile cache and MapLibre's ambient cache deleted, the online map drew
  the region's area from the region. This needed `MapLibre.setConnected(true)`: without it MapLibre holds
  every request back while Android reports no connectivity, and the map stayed blank.
- Still in airplane mode, a second download of the same area completed all 44 tiles from the first region.
- `HttpRequestUtil.setOkHttpClient` must be called after `MapLibre.getInstance`; before it the app crashes
  at startup.

## Left open

- Not checked on a physical phone.
- Not checked by hand: a download fed only by the browse cache (covered by `TileHttpClientTest`), and how
  quickly tiles appear after the network returns now that MapLibre no longer waits for a connectivity event.
- The routing-graph step after the tiles took about 47 of the 74 seconds of a 44-tile download on the
  emulator. It is outside this work.
