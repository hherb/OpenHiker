# Shared Tile Lookup — Android

Status: done 2026-12-24, merged in PR #119 (2026-12-25). Design:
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
  fails or the server answers with an error, and error responses, empty tiles and answers that are no image
  (`isTileImage`, #142) are never cached.
- The region download takes local tiles first, without the request rate limit (`collectTiles` in
  `TileDownloadService.kt`). A tile that is given up is left out, logged and counted: the result
  says how many tiles are missing, and a download that gets no tile at all fails and removes its files.
- A region file that fails to read is closed and set aside until the region list changes, so a damaged file
  is not read again for every tile. Android no longer deletes a region or routing database it finds
  damaged (`TileStore` and `RoutingStore` open them with a handler that only logs).
- The online maps reload their tiles when the network comes back (`onlineStates(...).networkReturns()` in
  `util/NetworkReturns.kt`). MapLibre 11.5.2 asks for a tile once and never again after a failure, and it
  keeps a source's tiles, failed ones included, until the source is a different one. The online style is
  therefore generated in code (`TileServer.mapStyleJson(generation)`, replacing the three files in
  `assets/styles/`), and each reload names the source differently.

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
- Map opened in airplane mode and left 75 seconds, then airplane mode switched off: before the reload was
  added no tile appeared within 3 minutes; with it the map was drawn 13 seconds after the switch (3 seconds
  for the network, the rest for Android to confirm it and for the tiles). Telling MapLibre "offline" then
  "online", and loading the same style again, were both tried first and changed nothing.
- With airplane mode on and MapLibre's ambient cache deleted, the online map drew from the shared tile
  cache. The region selector map loads with the generated style.

## Left open

- Not checked on a physical phone.
- Not checked by hand: a download fed only by the browse cache. `TileHttpClientTest` covers the client's
  only-if-cached answers and `CollectTilesTest` the download loop; nothing covers the two together.
- A tile that fails while the network is up (server error, timeout) stays blank until the map is moved
  away and back, as before this work: that is how MapLibre 11.5.2 treats any failed tile.
- On the main map, the reload on network return puts the camera back to the last position the map came to
  rest at (the region selector keeps its camera). An offline map is not reloaded.
- The routing-graph step after the tiles took about 47 of the 74 seconds of a 44-tile download on the
  emulator. It is outside this work.
- Deferred: #120 (tests that need Android SQLite or `ConnectivityManager`: the MBTiles on-disk contract and
  `onlineStates`).
- Deferred: #121 (on the map screen the download sheet closes when the download ends, so a failure or the
  missing-tiles note is seen only when the sheet is opened again).
- Done since (#122): the download tries a tile again only when the answer may change (no answer, an empty
  tile, 408, 429, 5xx), waits as long as `Retry-After` asks if that is longer than the backoff, gives the
  tile up if it asks for more than a minute, and asks once for a tile the server refuses (403, 404).
  `tileRetryDelayMs`, `retryAfterMs` and `fetchTileWithRetry` in `TileDownloadService.kt`, tested in
  `TileRetryTest`.
- Done since (#137): when the server asks for a pause, all tiles of the download wait (`TileServerGate`) and
  the progress says so. A pause of more than a minute, or one that keeps coming back, ends the requests; the
  region keeps the tiles it has. The user is told why tiles are missing and what to do
  (`tileFailure`).
- Done since (#145): a server that fails 36 tiles in a row, with none delivered in between, is not asked for
  the rest (`collectTiles`). Open: an expired cached copy hides the server's failure (#151).
- Done since: missing tiles are fetched later in the background
  (`docs/TODO/Android/incomplete-region-completion.md`).
- Done since (#123): the region list is read on first use, by the tile lookup too, so the first tile
  requests of a session no longer skip the regions, and a save can no longer overwrite a list that was not
  loaded or could not be read.
- Deferred: #124 (whether MapLibre's ambient cache keeps region-supplied tiles without expiry).
