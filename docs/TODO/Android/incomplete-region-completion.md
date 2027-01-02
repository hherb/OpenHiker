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
  with the tiles it should have, and adds the missing ones to a copy, which then replaces the file
  (`RegionRepository.updateTiles`). A write to the file itself could crash the app: MapLibre reads an open
  offline map with an SQLite of its own, which does not see the locks of Android's. Each batch is kept, also if
  the attempt is cancelled. It gives way to a download the user starts, stops if the region is deleted, and waits
  out the longest pause a server asked for as long as the app's process lives (`ServerRest`, #161), but for 5
  hours at most (#166; `MAX_PAUSE_HOURS`): a server that asks for more would else keep all regions from being
  completed. `collectTiles` reports that the server ended the requests before it writes the last batch
  (`onEndedByServer`), so the 15 minutes below also start if that write fails (#165).
- `RegionCompletionWorker` runs it in the background, only with a network: when the app is opened
  (`MainActivity.onStart`), 15 minutes after an incomplete download, and then at growing intervals (up to 5
  hours) until nothing is left to get. It survives a restart of the app or the device. Opening the app does not
  interrupt a running attempt.
- A server that fails tile after tile (#145) is not asked again just because the app is opened: for 15 minutes the
  scheduled attempt stays as it is, its growing interval included (#153; `ServerRest.isResting`). This does not
  apply if half or more of these tiles got no answer, since the network may be back. It does apply if the server
  ended the requests by asking for a pause, however short (#161).
- The Regions tab says how many tiles are missing and whether the app keeps trying or cannot get them. After an
  attempt it also says why the pending ones are still missing (#162; `TileCollection.pendingCause`). When a
  download ends and a server's pause still lasts, or an attempt meets one, the incomplete regions say "A map server
  asked for a pause." there (#166; `notePause`), but not in place of a problem on the device.
- A problem on the device that keeps a region from being completed (full storage, a missing or damaged file) is
  shown in the Regions tab in place of that note, with what to do about it (#150; `completionProblem`,
  `RegionRepository.completionProblems`). It is kept in memory only, until the next attempt.
- A region whose file does not name its map source (`tile_server`, written since 2026-12-24) is not completed.
  Older versions let the user choose the source but did not record it, so a guess could mix two map styles for
  good. The Regions tab then says that the missing tiles cannot be downloaded.

## Checked on an emulator (Medium Phone, API 36.1), 2026-12-29

With the real OpenTopoMap server: a region with 1 of 18 tiles had all 18 seconds after the network was there. A
region that claimed 18 tiles but held 12 was repaired too. The note in the Regions tab was read offline.

Again after the review of PR #148: a region with 3 of 47 tiles and an empty one got them all while the app was
left and opened again three times. A region without a recorded source was left as it was. An attempt that lost
the network midway kept its finished batches.

## Left open

- `completeRegions` has no unit test for the fetching, the random order of the missing tiles (#145) included: it
  needs Android SQLite (#120). What it does during a pause is tested in `CompleteRegionsPauseTest`. The pure parts
  are tested in `CollectTilesTest`, `TileRetryTest`, `RegionRepositoryTest`, `RegionTilesToFetchTest` and
  `ServerRestTest`, which also covers what a download tells `ServerRest` (`leavingServerAlone`).
- Routing data that could not be built is not tried again, and a download the system kills midway is lost (#147).
- Tiles the server refused are asked for again as long as others are pending, and a temporary 403 counts as final
  (#149).
- A problem on the device is forgotten when the app's process ends, and an attempt needs a network. So without one,
  a restarted app says again that it keeps trying. The reason for missing tiles is forgotten too. No reason is
  shown if the most frequent reason was a final refusal and no failure ended the attempt (the service reports only
  that reason, which does not hold for the pending tiles), if the attempt gave way to a download, or if WorkManager
  stopped it.
- An attempt still tries each incomplete region, even if the server failed for the one before. Otherwise a region
  whose tiles the server always fails for would keep the others from being completed.
- That a server failed is forgotten when the app's process ends. It is also not noticed when fewer than 36 tiles are
  missing: opening the app then asks for them at once. The 15 minutes hold for all map servers, and a download
  that succeeds meanwhile does not end them.
