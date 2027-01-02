# Incomplete Regions Complete Themselves — iOS

Status: done 2026-12-29. Android counterpart: `docs/TODO/Android/incomplete-region-completion.md`. macOS uses the
same code. watchOS downloads no tiles; it receives the completed region from the iPhone.

## What was built

- `Region.pendingTiles` counts the missing tiles that are worth another try: all but those the server refused for
  good. It is nil for a region of an older version, whose file is then checked once.
- `RegionCompleter` goes over the incomplete regions when the app comes to the foreground, 15 minutes after an
  incomplete download, at once when an incomplete region is sent to the watch, and every 15 minutes while tiles
  are missing. A pause the server asked for is waited out as long as the app is not restarted, but for 5 hours at
  most (#166; `maxServerPause`): a server that asks for more would else keep all regions from being completed.
- A download or an attempt that ends by a throw (a cancel, no tile at all, a failed write) returns no result, so
  `TileDownloader` itself tells the completer how long to leave the server alone (#165; its `leaveServerAlone`
  closure, `RegionCompleter.leaveServerAlone(for:rest:)`). The download screens do nothing for it.
- A server that fails tile after tile (#145) is not asked again just because the app is opened or a region is sent
  to the watch: the attempt waits until 15 minutes have passed since then (#153;
  `RegionTileDownload.serverFailed`). `RegionCompleter.tilesFetched` records the failure before the routing data is
  built. Tiles that got no answer do not count, since the network may be back. The same holds for a server that
  ended the requests by asking for a pause, however short (#161).
- `TileDownloader.completeRegion` adds the missing tiles to a copy of the region's file, and
  `RegionStorage.saveCompletedTiles` puts the copy in its place in one step. So a map, a transfer to the watch or
  a cancel never meets a half-written file. Apple's SQLite refuses to read a file that was replaced while it was
  open, so `TileStore.getTile` then opens the new one. The completion gives way to a download the user starts and
  stops if the region is deleted.
- A network outage no longer discards a download that has at least one tile.
- A region with no tile left to get is sent to the watch again. The watch replaces its old copy, and a map that is
  on screen shows the new tiles. A region the watch asks for is completed too (#141).
- The region list says how many tiles are missing and whether the app keeps trying while it is open or cannot get
  them. After an attempt it also says why the pending ones are still missing (#162;
  `RegionTileDownload.pendingCause`). A problem on the device (full storage, a missing or damaged file) is shown in
  place of that, with what to do about it (#150; `RegionCompleter.problem`). Both are in
  `RegionStorage.completionProblems`, in memory only, until the next attempt; opening the app makes one, unless the
  server is to be left alone. A region that is saved again, such as a copy from another device, loses its entry.
  When a server's pause begins, the incomplete regions say "A map server asked for a pause." there (#166;
  `RegionCompleter.notePause`), also one that is listed during the pause, but not in place of a problem on the
  device.

## Checked in a simulator (iPhone 17, iOS 27.0), 2026-12-29

With the real OpenTopoMap server: a region with 4 of 18 tiles had all 18 twelve seconds after the app started.

## Left open

- The app completes regions only while it runs. It has no background mode for it (see PR #40), so unlike Android
  it does nothing while it is closed.
- Not checked: the second transfer on a real iPhone and watch.
- Region files made before PR #138 have damaged metadata. Their map source is unknown, so they are not completed.
- Routing data that could not be built is not tried again, and a download the system kills midway is lost (#147).
- Tiles the server refused are asked for again as long as others are pending, and a temporary 403 counts as final
  (#149).
- No reason is shown if the most frequent reason was a final refusal and no failure ended the attempt (the
  downloader reports only that reason, which does not hold for the pending tiles), or if the attempt gave way to a
  download.
- With a full storage, each attempt fetches tiles it cannot keep (#154).
- An attempt still tries each incomplete region, even if the server failed for the one before. Otherwise a region
  whose tiles the server always fails for would keep the others from being completed.
- That a server failed is forgotten when the app is restarted. It is also not noticed when fewer than 36 tiles are
  missing: opening the app then asks for them at once. The 15 minutes hold for all map servers, and a download
  that succeeds meanwhile does not end them.
