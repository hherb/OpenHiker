# Incomplete Regions Complete Themselves — iOS

Status: done 2026-12-29. Android counterpart: `docs/TODO/Android/incomplete-region-completion.md`. macOS uses the
same code. watchOS downloads no tiles; it receives the completed region from the iPhone.

## What was built

- `Region.pendingTiles` counts the missing tiles that are worth another try: all but those the server refused for
  good. It is nil for a region of an older version, whose file is then checked once.
- `RegionCompleter` goes over the incomplete regions when the app comes to the foreground, 15 minutes after an
  incomplete download, and every 15 minutes while tiles are missing. A pause the server asked for is waited out.
- `TileDownloader.completeRegion` adds the missing tiles to a copy of the region's file, and
  `RegionStorage.saveCompletedTiles` puts the copy in its place in one step. So a map, a transfer to the watch or
  a cancel never meets a half-written file. It gives way to a download the user starts.
- A network outage no longer discards a download that has at least one tile.
- A region that got its last tile is sent to the watch again, and the watch replaces its old copy. A region the
  watch asks for is completed too (#141).
- The region list says how many tiles are missing and that the app keeps trying while it is open.

## Checked in a simulator (iPhone 17, iOS 27.0), 2026-12-29

With the real OpenTopoMap server: a region with 4 of 18 tiles had all 18 twelve seconds after the app started.

## Left open

- The app completes regions only while it runs. It has no background mode for it (see PR #40), so unlike Android
  it does nothing while it is closed.
- Not checked: the second transfer on a real iPhone and watch.
- Region files made before PR #138 have damaged metadata. Their map source is unknown, so they are not completed.
- Routing data that could not be built is not tried again, and a download the system kills midway is lost (#147).
