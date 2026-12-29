# Incomplete Regions Complete Themselves — Android

Status: done 2026-12-29. Apple counterparts, done the same day:
`docs/TODO/iOS/incomplete-region-completion.md` and `docs/TODO/macOS/incomplete-region-completion.md`.

## Context

A region download on a poor connection is kept with the tiles it got, because an incomplete map is better than
none. Before this change the holes stayed until the user deleted the region and downloaded it again.

## What was built

- `RegionMetadata.pendingTiles` counts the missing tiles that are worth another try: all but those the server
  refused for good (403, 404). It is null for a region of an older version; `tilesToFetch` then estimates the
  number for the region list.
- `TileDownloadService.completeRegions` goes over every region whose `pendingTiles` is not 0, compares its file
  with the tiles it should have, and adds the missing ones to the same file. Each batch is kept, also if the
  attempt ends early. It gives way to a download the user starts, and waits out a pause the server asked for.
- `RegionCompletionWorker` runs it in the background, only with a network: when the app is opened
  (`MainActivity.onStart`), 15 minutes after an incomplete download, and then at growing intervals (up to 5
  hours) until nothing is left to get. It survives a restart of the app or the device.
- The Regions tab says how many tiles are missing and that the app keeps trying.
- A region whose map source is unknown cannot be completed. It is recorded as having nothing left to get.

## Checked on an emulator (Medium Phone, API 36.1), 2026-12-29

With the real OpenTopoMap server: a region with 1 of 18 tiles had all 18 seconds after the network was there. A
region that claimed 18 tiles but held 12 was repaired too. The note in the Regions tab was read offline.

## Left open

- `completeRegions` has no unit test: it needs Android SQLite (#120). The pure parts are tested in
  `CollectTilesTest`, `TileRetryTest`, `RegionRepositoryTest` and `RegionTilesToFetchTest`.
- Routing data that could not be built is not tried again, and a download the system kills midway is lost (#147).
