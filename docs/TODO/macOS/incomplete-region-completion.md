# Incomplete Regions Complete Themselves — macOS

Status: done 2026-12-29. Same code as iOS (`RegionCompleter`, `TileDownloader.completeRegion`,
`RegionStorage.saveCompletedTiles`); see `docs/TODO/iOS/incomplete-region-completion.md`.

- `OpenHikerMacApp` starts the completer when the app becomes active, `MacRegionSelectorView` after an incomplete
  download, and `MacRegionsListView` shows the number of missing tiles and why the last attempt did not get them.
- Built, but not tried by hand on a Mac.
