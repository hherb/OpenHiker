# Shared Tile Lookup — Android

Status: in progress. Design: `docs/planning/2026-12-23-shared-tile-lookup-design.md`. Plan:
`docs/planning/2026-12-24-shared-tile-lookup-android-plan.md`. Apple counterparts:
`docs/TODO/iOS/shared-tile-lookup.md` and `docs/TODO/macOS/shared-tile-lookup.md`.

## Context

Tile servers take about a second per tile. The map fetched every browse tile from the server even when the
same tile was in a downloaded region, and a region download fetched tiles again that the user had just
looked at while choosing the region.

## To build

- A tile request is answered in a fixed order: downloaded regions of the same map source, then a disk cache
  shared by browsing and downloading, then the network, which also fills the cache.
- New downloads record their map source in the MBTiles `metadata` table under `tile_server`. Regions without
  the key are read by their `attribution`, and as OpenTopoMap when they have none.
- MapLibre is given a client derived from the app's tile HTTP client, so browsing shares the lookup and the
  cache.
- The region download takes local tiles first, without the request rate limit.
