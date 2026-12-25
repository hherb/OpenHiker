# Shared Tile Lookup — macOS

Status: not started; gets its own plan after Android. Design:
`docs/planning/2026-12-23-shared-tile-lookup-design.md` (section "iOS and macOS"). Android counterpart:
`docs/TODO/Android/shared-tile-lookup.md`.

## Context

The browse maps use a plain `MKTileOverlay(urlTemplate:)`, which fetches every tile from the server even
when the same tile is in a downloaded region. Only `TileDownloader` reads the `Caches/TileCache/` disk
cache, and browsing never fills it.

## To build

- One `MKTileOverlay` subclass that answers a tile from downloaded regions of the same map source, then the
  disk cache, then the network, and replaces every plain URL overlay.
- `TileDownloader` uses the same lookup and writes `tile_server` into the MBTiles metadata.
- A 30-day cache lifetime and a 250 MB cap on `Caches/TileCache/`.
- From the Android review (PR #119): a region file that fails to read is set aside until the region list
  changes instead of being read again for every tile; a tile the download cannot get is logged and counted,
  and the user is told how many are missing.
- Retries (#135, Android #122). `TileDownloader` makes one request per tile today: a tile that is not a 200
  is dropped without a count, and one network error ends the whole download. Try again after no answer, an
  empty tile, 408, 429 and 5xx (four attempts, waiting 2 s, 4 s and 8 s), wait as long as `Retry-After`
  asks, up to a minute, and ask once for a tile the server refuses (403, 404). Android: `tileRetryDelayMs`
  in `TileDownloadService.kt`.
