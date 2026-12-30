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
  changes instead of being read again for every tile.

## Done

- Retries, the count of missing tiles and the message to the user (#135), in `TileDownloader.swift`, which
  iOS and macOS share. The policy is Android's (#122). A download also stops asking when no
  request of a batch of up to 150 tiles gets an answer, and either two tiles got none or one waited in vain for
  a connection. Android has no such rule; it counts unanswered tiles among the 36 below. The download fails
  with the network error only if it has no tile at all.
- A server that answers but fails for 36 tiles, in batches of which it delivers none, is not asked for the
  rest (#145). Android counts tile by tile.
- The pause that all tiles share when the server asks for one, and the reason for missing tiles (#137), as on
  Android.
