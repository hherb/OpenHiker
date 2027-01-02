# HANDOVER

Working notes for picking up in-flight work. Each section is one self-contained slice: what's known, where to
start, and how to verify. Remove a section once its slice has landed. Add a new section when handing off new
work. Planned work that has not started lives in `ROADMAP.md`.

Last updated: 2027-01-02.

---

## State of the project

Four platforms. Apple (iOS, watchOS, macOS) share `Shared/` in one Xcode project. Android is a separate Gradle
project in `OpenHikerAndroid/` with modules `core` (pure Kotlin) and `app`.

- **iOS, watchOS, macOS:** feature-complete for the original roadmap (`docs/planning/roadmap.md`, phases 1–6:
  metrics and HealthKit, waypoints, saved hikes, offline A* routing, planning and guidance, export, iCloud
  sync, the native macOS app). Since then: P2P sharing, mapless trail display, on-demand tile requests from the
  watch, periodic route sync, and a watchOS toolbar below the map.
- **Android:** phases 1–5 merged (PRs #14, #20, #26, #33, #34). MapLibre offline maps, A* routing, navigation,
  history, waypoints, export, community routes, cloud-drive sync, settings. Last Android change: 2027-01-02 (a
  server's pause survives a failed download, has a limit and shows in the region list, #165, #166).
- **Largest region** (#157; Android, iOS, macOS): 100,000 map tiles, and no area across 180° longitude. The limit
  was decided on 2027-01-01. The rule and its texts are in `downloadProblem` (`BoundingBox` in Swift, `TileRange`
  in Kotlin); Swift also refuses an eastern edge at exactly 180°, because `TileCoordinate` takes it for -180°.
  `downloadRegion` enforces it, also for the watch's tile requests, and the download screens show the reason and
  disable the button. On iOS that is the button in the sheet: the one on the map's card stays enabled, because the
  zoom levels are changed in the sheet. Regions that are already listed are not checked: a larger one is still
  completed. Checked on the Android emulator at the 180° line; the iOS and macOS screens were only built.
- **Android region download screen** (`RegionSelectorScreen`, found on a phone). Its map could not be moved: the
  overlay for drawing the area took every gesture, as any Compose sibling with a `pointerInput` does, even an idle
  one. The overlay now has one only after "Select Area", as on iOS, and until the drag ends (iOS: until "Done").
  The map starts at the main map's last position (`MapViewModel.savedCamera`), keeps its own when the phone is
  rotated, does not rotate or tilt itself, and the drawn area follows it. The place search uses the phone's
  `Geocoder` (`findPlaces`, `service/location/PlaceSearch.kt`), and its field is hidden on a phone without one;
  iOS and macOS use MapKit. The gestures have no automated test. Scrolling, double-tap zoom and drawing were
  checked on a phone; rotating it and the search without a network on an emulator; pinch zoom was not. Open:
  landscape (#159) and the privacy texts (#158).
- **Incomplete regions complete themselves** (Android, iOS, macOS). A download keeps the tiles it got, and the app
  adds the missing ones later under the same region id. `pendingTiles` in the region list counts the missing tiles
  worth another try (not those refused for good); null means an older region whose file is checked once. Android:
  `TileDownloadService.completeRegions`, run by `RegionCompletionWorker` with a network, also while the app is
  closed. Apple: `RegionCompleter`, only while the app runs (`TileDownloader.completeRegion`,
  `RegionStorage.saveCompletedTiles`); iOS then sends the region to the watch again. Both fill a copy of the file
  that replaces the original in one step. Never write to a listed region's file: on Android an open offline map
  could crash. Apple's SQLite learns a moment late that an open file was replaced, so `TileStore.getTile` also
  opens the file again when a tile is missing and the file is not the one it opened. A stale `-journal` next to the
  copy would damage it, so both empty the copy's folder first. An Android file from before 2026-12-24 does not name
  its map source and is not completed. Both give way to a download the user starts and wait out the server's pause.
  Tests: `RegionCompleterTests`, `TileDownloaderTests`, `RegionStorageTests`; on Android the completion loop itself
  is untested (#120). Details and open points: `docs/TODO/<platform>/incomplete-region-completion.md`. A problem on
  the device (full storage, a missing or damaged file) is shown in the region list in place of the "keeps trying"
  note, with what to do (#150). It is kept in memory until an attempt works: `completionProblems` in Apple's
  `RegionStorage` and Android's `RegionRepository`; the texts are in `RegionCompleter.problem` and
  `completionProblem`, the same on both. Only a missing file, or one SQLite cannot read as a map, leads to the
  advice to delete the region, so `TileStoreError` carries SQLite's result code (Apple) or the cause (Android).
  After an attempt that left tiles pending, the same entry holds the missing-tiles note with the reason (#162;
  `pendingCause`, `missingTilesNote(cause)`), such as "The map server has a problem (HTTP 503)."; on Android
  `updateTiles` sets it. On Apple a region that is saved again, such as a copy from another device, loses its entry
  (`saveRegion`). While a server's pause lasts, a region that is not tried says "A map server asked for a pause."
  there (#166; `RegionCompleter.pauseCause`, `SERVER_PAUSE_CAUSE`). That note also replaces a problem on the device
  until the next attempt. Follow-ups: #149 (refused tiles), #154 (full disk on Apple). **Still to do:** see on a
  real iPhone and watch that a completed region replaces the watch's copy, also while that map is on screen.
- **Android tiles** (PRs #118, #119). A region download fetches up to 18 tiles at once (6 per host, a new request
  at most every 50 ms; `mapConcurrently`) and writes them in batches of 150, one transaction per batch. Browsing
  and downloading load tiles through one lookup: a downloaded region of the same map source (`RegionTileLookup`),
  then a 250 MB disk cache (tiles kept 30 days), then the network (`LocalTileInterceptor`, `buildTileClient` in
  `NetworkModule`). The online maps reload their tiles when the network returns. A tile that is given up is
  counted, and the user is told how many are missing. A failed tile is tried again only when the answer may change
  (#122; `tileRetryDelayMs`, `retryAfterMs` and `fetchTileWithRetry` in `TileDownloadService.kt`, tested in
  `TileRetryTest` against MockWebServer): no answer, an empty tile, 408, 429 and 5xx get up to four attempts,
  waiting 2 s, 4 s and 8 s, or as long as `Retry-After` asks if that is longer. A tile the server refuses (403,
  404) is asked for once. All requests of a download, retries included, pass one `TileServerGate` (#137): it keeps
  them 50 ms apart, and a 429, or a retryable answer with `Retry-After`, pauses them all (status
  `WAITING_FOR_SERVER`, "The map server asked for a pause. Waiting…"). The server is not asked for any more tiles
  if it wants more than a minute, or if a tile was told to wait on its last attempt and no other tile arrived since
  its first. The region then keeps the tiles it has; a download without any tile fails. The missing-tiles note and
  the failure message say why tiles are missing and what to do (`tileFailure`, `missingTilesNote`): the reason that
  ended the requests, else the most frequent one. A server that fails 36 tiles in a row with none delivered in
  between is not asked for the rest either (#145; `MAX_GIVEN_UP_IN_A_ROW` in `collectTiles`, Apple
  `maxGivenUpInARow`); refused tiles (403, 404) do not count. Apple judges whole batches of 150: it asks for all
  tiles of a batch at once, so those that are given up come last, and a batch of which a tile was delivered resets
  the count. A completion asks for its tiles in random order, all zoom levels mixed, so a block of tiles the server
  always fails for cannot keep the others from being asked for. After such an end, opening the app starts no
  completion for 15 minutes (#153): Apple waits out the rest (`RegionCompleter.serverRestEnd`), Android leaves the
  scheduled work as it is (`ServerRest`, which also keeps the longest pause any server asked for). The same holds
  after a pause that ended the requests, however short (#161). A pause is remembered for 5 hours at most (#166;
  `maxServerPause`, `MAX_PAUSE_HOURS`), so a server that asks for a year cannot stop all completion. A download or
  an attempt that ends by a throw (a cancel, no tile, a failed write) is not forgotten either (#165): Apple's
  `TileDownloader` tells the completer itself (its `leaveServerAlone` closure, so the download screens do nothing
  for it and `TileDownloadError.noTiles` carries no pause), and Android's `collectTiles` reports the end before it
  writes the last batch (`onEndedByServer`). Tiles without an answer are the network's fault: Apple does not count
  them, Android goes by the majority of the 36. After a failure an attempt still tries every region; while a pause
  lasts it tries none and says so in the region list. Kept in memory only. Not covered: on Android an expired
  cached copy hides the server's wait (#151). A 2xx answer is a tile only if the server calls it an image
  (`Content-Type: image/…`) or it starts with the PNG signature (#142; `isTileImage` in `NetworkModule.kt`, same
  rule as Apple's `TileDownloader.isTileImage`). Any other one, such as an error page sent with status 200, is not
  kept in the disk cache (browsing included), and the download tries it again like an empty tile. An answer cached
  or stored before this fix is not checked. The last step of a download, adding the region to the list and
  reporting it complete, cannot be cancelled (`listFinishedRegion`, #129): the save used to throw when a cancel
  arrived while it wrote, and the download then deleted the files of a region that was already on the list. A
  cancel before that step still removes the files. Details, emulator checks and open points:
  `docs/TODO/Android/shared-tile-lookup.md`. iOS and macOS are not started (see `ROADMAP.md`).
- **Apple region download** (#135, `TileDownloader`, iOS and macOS) uses the same retry policy
  (`tileRetryDelay`, `retryAfter(in:now:)`, `fetchTile`), the same shared pause (#137; `RegionDownload`,
  `waitForTurn`, status `.waitingForServer`) and the same texts (`failure`). After a stop it still adds the
  tiles that are in `TileCache`. `downloadRegion` returns a `RegionTileDownload`: the file, `totalTiles`,
  `storedTiles` (now the region's tile count) and `missingTilesNote`, which the three download screens show as
  a "Map Incomplete" alert. A tile request from the watch only logs it (#82). A download that fails or is
  cancelled deletes its file; its tiles stay in `TileCache`. The four download callers end with
  `RegionStorage.saveDownloadedRegion` (#140): it checks for a cancel, saves the region, and deletes the map
  file and the routing database if either fails, as Android does. So a cancel during the routing build on the
  iOS map screen saves nothing. A P2P receive still uses `saveRegion` (#130). Two rules Android does not have,
  because the session waits up to 300 s for a connection (`waitsForConnectivity`). A request that took that
  long waited in vain for a connection and is the tile's last (`waitedForConnection`); one that seems to have
  taken over 360 s was held up by a suspended app and is tried again. A batch (up to 150 tiles) in which no
  request got an answer ends the requests if two tiles got none or one waited in vain; the download fails with
  the network error only if it has no tile. A single unanswered tile is only left out. The session keeps no
  HTTP cache, or an empty tile could answer its own retry. Tests: `TileDownloaderTests` (a `URLProtocol` stub
  behind the app's own session configuration). Found on the way: `WritableTileStore` bound strings SQLite read
  after they were freed, so region files made on iOS and macOS before this fix hold damaged `metadata` (name,
  zoom range, bounds). Their tiles are fine; the route planner then falls back to zoom 0 to 22. A 2xx answer
  that is no image is tried again like an empty tile and never stored or cached (#142, `isTileImage`, see
  Android tiles above). Open from the review of PR #138: the download stops while the phone is locked (#139).
- **Android region list** (#123). `RegionRepository` reads `regions_metadata.json` on first use, whichever
  call comes first: `loadAll`, a change, or the tile lookup's blocking `regionsForTileLookup`. So a save after
  process death no longer writes a list that holds only the new region, and the first tile requests of a
  session find the regions. A list that cannot be read is never written over: `save`, `rename` and `delete`
  throw, the Regions tab shows `loadError` in a red card (and hides the empty state), the route planner's
  region dropdown shows it in place of "No regions downloaded", and a download fails before it fetches a tile.
  The list is written with `writeTextAtomically` (`util/AtomicFileWrite.kt`: a temp file that is synced and
  then renamed over the old one; `PlannedRouteRepository.save` and `SyncStateStore` use it too, #129), and the
  in-memory list changes only after the write. A blank file reads as an empty list. The route planner loads
  the list too, since it can be the first screen after Android restores the app. Follow-ups: #126 (an
  unparseable list has no way out except clearing the app's data), #128 (the map does not report an unreadable
  list; the error card cannot be retried or dismissed).
- **Apple region list** (#125, same rule as Android #123). `RegionListFile` (`Shared/Storage/`) reads and
  writes `regions_metadata.json` on all three platforms. A missing or blank file is an empty list; a file
  that cannot be read or decoded throws `RegionListError.unreadable` and is never written over. `update`
  (the only way to write) reads the list from disk, applies the change and writes it with `.atomic`, under
  a lock. Change one field of the stored record inside its closure; do not save a whole record built from
  an older copy (`renameRegion`, `markRoutingDataBuilt`, the watch's `updateRegionList`). `Region` and
  `RegionMetadata` use synthesized `Codable`, so a new field must be optional, or every stored list becomes
  unreadable (`testListsInTheStoredFormatAreRead`). iOS and macOS: `RegionStorage`'s changes throw, and
  `loadError` is published. The region lists show it in an orange banner and hide the empty state, the
  route planner's region picker shows it, and a rename or delete that fails shows a "Region Problem" alert.
  Downloads (both iOS download screens, macOS, the watch's tile request) and a P2P receive (at the
  manifest) call `loadRegionsOrThrow()` first, so they fail before the first tile. A P2P receive that
  failed stays failed when the sender's `done:` arrives. `deleteRegion` takes the region off the list
  before it deletes the files, and throws `RegionDeleteError.filesNotDeleted` if a file cannot be deleted.
  `deleteRegions(at:)` resolves its offsets first. watchOS: `WatchConnectivityReceiver` publishes
  `regionListError` (read) and `regionSaveError` (write), shown as "Region list problem" in the Regions
  tab. While the list is unreadable, a region from the iPhone is not added to the stored list (its file
  stays in `regions/`; the tab may still show its name from the phone's application context) and the watch
  does not ask the iPhone for one. The iPhone answers a tile request with `"error"` when its own list is
  unreadable, and the watch then stops waiting. Tests: `RegionStorageTests` (the store takes its folder in
  `init(documentsDirectory:)`) and `PeerTransferServiceTests`. Follow-up: #130 (no way out of an unreadable
  list, unlisted files after a failed save, the maps do not report it), #132 (failures that are only
  printed), #133 (no tests for the watch's receiver).
- **Android cloud-drive sync** (`service/sync/`) covers planned routes, saved routes (track Base64) and
  waypoints (photo and thumbnail Base64), one `SyncChannel` per type. `SyncStateStore`
  (`data/sync/`) keeps this device's last-sync time and the deletions not yet in the manifest. The
  repositories record a tombstone on every delete. The manifest's own timestamp is informational only.
  Decisions are pure functions in `SyncRules.kt`: when an item exists both locally and in the cloud, the
  newer copy wins (`reconcile`), so an old last-sync time never overwrites a newer edit (#69). A manifest
  that exists but cannot be read stops the sync, so other devices' tombstones are never lost. A mutex
  serialises "Sync now" and the worker. `SyncWorker` reads the folder URI from
  `UserPreferencesRepository`. Before this fix it read an unused SharedPreferences file, so background
  sync never ran. Only Android reads this folder; Apple platforms sync through iCloud.
- **Android sync errors reach the user** (#72, Apple counterpart #78/#81/#84). `CloudDriveSyncEngine.sync`
  records every sync's errors in `SyncStateStore` (`lastErrors`, on disk, so background failures survive until
  the app opens) and publishes `isSyncing`. `SyncStatusBanner` (`ui/sync/`) shows them above every tab, with
  Retry (a spinner during any sync) and Dismiss. Settings shows the last clean sync time. A revoked folder
  permission gives "Sync folder unavailable". `SyncWorker` retries with backoff only when every error may
  clear by itself (`SyncResult.retryable`; an `IOException` not caused by a parse error, `isTransient` in
  `SyncRules.kt`). A revoked or missing folder, an unparseable manifest or cloud file, a skipped local file or
  a database error returns `failure()`, so the next period runs instead of a retry that re-uploads everything
  since the last clean sync (#100). The folder check is the pure `folderErrorResult`. A corrupt
  `sync_state.json` is copied aside and sets `stateWasReset`, shown until dismissed. Settings no longer saves
  a folder whose permission it could not keep, syncs right after a folder is chosen (so a stale "choose the
  folder again" error clears), and clears the errors when sync is turned off. An outcome that cannot be saved
  still reaches the banner.
- **Android `PlannedRouteRepository.save` and `delete` throw** on a failed write or delete and then leave the
  in-memory list unchanged, as Apple's `PlannedRouteStore` does. `save` writes a synced temp file and renames
  it, so a failed write keeps the old copy. Callers show the error; the route detail screen closes only after
  a successful delete; the sync engine counts the item as failed (#68).
- **Android planned-route reads** tell "missing" from "broken" (#74). `getById` returns null only for a
  missing file and throws `IOException` for an unreadable one. `loadAll` throws if the directory cannot be
  created or listed (the list is then left unchanged, so sync never treats every route as missing). It
  returns the skipped files (`SkippedRouteFile`) and publishes them in `skippedFiles`. The navigation screen
  shows a load error instead of staying blank.
- **Unreadable planned-route files** (#77 Android, #80 Apple; same rule on both). Sync never uploads such a
  file or writes a cloud copy over it: the read failure may be temporary, and the file may hold an unsynced
  edit. A tombstone for a file named `<uuid>.json` still deletes it. Otherwise the user deletes it: on
  Android with "Delete unreadable route files" in the sync banner (`deleteSkippedFiles`, then a sync); on
  Apple with "Delete Unreadable Files" in the route-list banner (iOS, macOS, watchOS;
  `PlannedRouteStore.deleteUnreadableFiles`, then an iCloud sync on iOS and macOS). The delete records no
  tombstone, so a cloud copy of the route comes back at the next sync. Until then, Android reports
  "cannot read local file …" in each sync (`SyncResult.retryable` false). Apple reports "N iCloud routes
  not downloaded because the local files cannot be read" when a cloud copy is held back. Pure rules:
  `cloudEntityAction`, `localIdsToDelete` and `channelResult` (`SyncRules.kt`);
  `CloudSyncManager.plannedRoutesToMerge` and `unreadableRoutesToDelete`. On Android the planned-route
  list offers the same delete (see below). Follow-ups (#104): the delete takes the file names the confirmation
  showed, so a file that broke later is kept. A tombstone delete also drops the file from the unreadable list.
  Apple `performSync()` or a push-notification pull (not wired up yet) asked for during a sync makes it run
  once more when it ends (`RunCoalescer`, #107), and a pull reports both unreadable iCloud records and
  held-back routes (`SyncError.several`, split by `runSteps`). Android with sync off or no sync folder clears
  the stored errors after the delete, since no sync can replace them. The Apple dialogs keep the list they
  opened with, and both platforms sync after a partial delete failure too, still showing why a file was not
  deleted. Edge cases (#107): Apple's tombstone delete removes the unreadable file by its URL
  (`deleteUnreadableFiles`, which returns what it deleted), so a lowercase `<uuid>.json` is found too.
  Android's delete flow syncs only with sync on (pure `afterRouteFileDelete`), "Retry" checks it too, and
  `runReporting` returns its failure. The banner keeps one failure line per kind of failure (`actionErrors`,
  keyed by what failed; Retry and the follow-up sync share one), so neither the follow-up sync nor a
  concurrent Retry hides a delete error, and the delete flow does not hide a Retry error (#110). Dismiss
  hides the lines shown when tapped. The startup scan of planned routes reports an unreadable folder in the
  banner too, since with sync off nothing else does. A successful action clears its own line again, so a
  Retry that succeeds after the follow-up sync failed leaves no stale "Sync failed" line (#113). A
  preferences read failure no longer crashes the banner: `SyncStatusViewModel` applies
  `orDefaultsOnReadError` (the defaults with `UserPreferences.readError` set), shows a "Cannot read your
  settings" line that Dismiss hides, and a delete then neither syncs nor clears the stored errors (#112).
  Every other reader of the preferences survives a read failure too (#115). Settings and the map re-read with
  capped backoff (`retryOnReadError`, 1 s doubling to 60 s over the flow's lifetime) and emit nothing in
  between, so they never act on defaults; the banner's `orDefaultsOnReadError` retries the same way, so Retry
  comes back once the file reads again. Settings re-reads the folder before `setSyncEnabled` and `syncNow` act
  on it, and a failed save shows in its snackbar. `SyncWorker` returns `retry()`. A file that cannot be parsed
  is replaced by the defaults (`ReplaceFileCorruptionHandler`, `resetAfterCorruption`) with a
  `settings_were_reset` flag; the banner shows `SETTINGS_RESET_NOTICE` until Dismiss clears the flag. The
  map's own `map_preferences` store resets without a notice and only logs resets, failed reads and writes.
- **Android planned-route list** (#102). The Routes tab is `PlannedRouteListScreen`
  (`PlannedRouteListViewModel`, `ui/routing/`), as Apple's `PlannedRoutesListView`. It shows the routes
  newest first, opens `RouteDetailScreen`, and has a "Plan route" button for the planner (now the
  full-screen `route_planning` destination with its own back arrow: inside the tab bar, tapping Routes
  restored the planner). A red card lists a folder error and the unreadable files, with "Delete
  unreadable route files". The empty state is hidden while that card shows. The delete runs through the
  activity-scoped `SyncStatusViewModel` that `AppContent` hands to the banner and the NavHost, so its
  errors show in the banner. Both use `DeleteUnreadableRouteFilesDialog`. `RouteDetailViewModel.deleteRoute`
  deletes by the navigation id, so a route that failed to load can be deleted. A loaded route gets a
  tombstone; one that failed to load loses only its local file (`deleteSkippedFiles`, as #77), so a good
  sync copy comes back. Fixed along the way: the planner's "Navigate" passed the region id, so
  turn-by-turn always reported "Route not found". It now needs the saved route (`savedRouteId`, set by the
  pure `stateAfterSave`), and "Save" is disabled once saved. `app` unit tests
  set `unitTests.isReturnDefaultValues`, so ViewModel error paths that call `android.util.Log` can run on
  the JVM (#23). Not ported: Apple's swipe-to-delete and context-menu rename in the list (both are on the
  detail screen).
- **Apple planned-route reads** (#75) match Android. `PlannedRouteStore.loadAllFromDisk()` throws when the
  folder exists but cannot be listed, so the planned-route part of the iCloud sync stops instead of
  overwriting local edits. It returns the skipped files (`SkippedFile`: URL, reason, `routeID`), which
  sync logs. `loadAll()` leaves `routes` unchanged on a folder error and publishes `loadErrors` and
  `unreadableFiles`. The iOS Routes tab, the iOS Navigate
  route picker, macOS and watchOS show them and hide the "No Planned Routes" empty state.
  `fetchForRegion` throws on a folder error and calls `loadAll()` when it skipped files, so transfers
  report them too. Unused `fetch(id:)` is gone. The store takes its folder in `init(storageDirectory:)`
  for tests (`PlannedRouteStoreTests`).
- **Apple iCloud sync errors reach the user** (#78, #81). `CloudSyncManager` runs the upload and the download
  of saved hikes, waypoints and planned routes as six separate steps (`runSteps`), so one failing step no
  longer stops the others. Each sync,
  launch error and push-notification pull is recorded in `CloudSyncStatus.shared` (`@MainActor`, last clean
  sync time plus "part: reason" errors), which replaced the unobserved `cloudSyncCompleted` notification.
  iOS shows a red banner above every tab (Retry, dismiss); macOS shows "Sync failed" in the sidebar and the
  errors or last sync time in Settings → Sync. watchOS does not sync with iCloud. Tests:
  `CloudSyncManagerTests`.
- **Apple iCloud account and progress feedback** (#84). `CloudSyncStatus` also publishes `isSyncing` (iOS
  Retry turns into a spinner; macOS shows "Syncing…" and disables Sync Now) and `accountNotice`. No signed-in
  account is not an error: iOS shows a grey notice whose dismissal is kept in `UserDefaults` until the account
  status changes, and macOS shows "iCloud off". A restricted or undeterminable account is an "iCloud: …"
  error. The mapping is `CloudKitStore.accountCheck(for:)`, published by `CloudSyncManager.publish(_:to:)`.
  Every `performSync` checks the account first, so a sign-in or sign-out while the app runs is seen at the
  next sync.
- **Apple CloudKit errors keep their code** (#86). Saves and fetches throw `CloudKitStoreError.cloudKit`
  (`CloudKitStore.wrap`, which unwraps a single-record `.partialFailure`). `retryWithBackoff` (now static,
  with an injectable sleep) retries only `transientErrorCodes` among `CKError`s (plus errors that are not
  `CKError`s) and honours `retryAfterSeconds` up to `maxServerRetryDelay` (30 s) (`retryAdvice(for:)`).
  `setupSubscriptions` lists the existing subscriptions, saves only the missing ones and returns the failures.
  `performSync` retries them before and after its steps while they are not ready and reports "iCloud: change
  notifications unavailable (…)". A missing record type (Development before the first push) is logged only.
  Matching it relies on the "Did not find record type" text, which is not checked for subscription saves.
  Deferred: #98 (force-push while subscriptions are not ready).
  Android counterpart landed (#72, see above).
- **Apple iCloud pulls read every record** (#85). `CloudKitStore.fetchAll(recordType:decode:)` follows the
  query cursor to the last page (`collectPages`). A record that fails to load or decode is logged and kept as
  a "record: reason" entry in `FetchResult.skipped`; the pull merges the readable records, then throws
  `unreadableRecords`, so the banner reads "Saved hikes (download): 2 records could not be read: …". The
  decoders are static and throwing; a waypoint without coordinates or a record with a broken `hikeId` or
  `regionId` counts as unreadable. The error names at most 3 records and counts the rest. A query error
  "is not marked queryable" (missing `recordName` index) is now reported, not read as an empty result. Tests:
  `CloudKitStoreTests`. Deferred: #90 (unreadable records never heal, merge write errors).
- **Apple iCloud deletions** (#89). `RouteStore`, `WaypointStore` and `PlannedRouteStore` `delete(id:)` queue
  the item's record name (its `cloudKitRecordID`, else its UUID, which an in-flight upload uses) in
  `CloudDeletionQueue` (`Shared/Services/`, kept in `UserDefaults`; a no-op on watchOS, which does not sync
  with iCloud). Each sync runs a "(delete)" step per type before its upload (`CloudKitStore.delete(recordID:)`;
  a record already gone counts as deleted; a failed record moves to the back of the queue). Uploads do not
  write back a queued item, and pulls skip queued records, so a deleted item does not come back. Tests:
  `CloudSyncManagerTests`, `PlannedRouteStoreTests`, `CloudKitStoreTests`.
- **Apple iCloud deletions from other devices** (#91). The "(delete)" step saves a `DeletedRecord` tombstone
  (`CloudKitStore.Tombstone`, record name "type.name") before it deletes the record. Each sync starts with
  "Deletions from other devices": it fetches every tombstone and deletes the matching synced local items,
  even with unsynced edits (deletion wins, as on Android). One failed local delete does not stop the others.
  Uploads and pulls skip tombstoned records, and uploads fail with "Skipped until deletions from other
  devices can be checked" when this sync could not read the tombstones. Tombstones are never pruned. A
  never-synced item under a tombstoned UUID was added again (a re-downloaded community route, a P2P import,
  a watch hike), so its upload deletes the tombstone instead (`CloudSyncManager.uploadAction`). P2P import
  drops the sender's `cloudKitRecordID`. Tombstones, not "missing from iCloud", mark a deletion, so signing
  in to another iCloud account deletes nothing. The #92 review follow-ups (#93) landed with it: a tested
  pull filter (`itemsToMerge`), the write-back race closed, `RouteStore.delete` reads only
  `cloudkit_record_id`, and `CloudKitStore.delete` throws the `CKError` itself.
- **Apple route guidance** (iOS `iOSRouteGuidance`, watchOS `RouteGuidance`; shared helpers in
  `Shared/Models/`, compiled into the iOS and watchOS targets only):
  - `RouteProjection` places each fix on the route. Among segments within 20 m of the nearest one or within
    the 50 m off-route threshold, it picks the one that best fits the session's high-water mark of progress,
    so loop and out-and-back routes do not jump to the wrong leg (#44, PR #45). When the fix has a trusted
    course (`courseAccuracy` ≤ 30°), candidates pointing more than 90° away from it are skipped first, so
    guidance started on an out-and-back's return leg follows that leg (#46, PR #48). The course
    picks the leg only until the first fix with a trusted course is accepted, so a short turn-back later
    cannot jump guidance to the other leg.
  - `FixPlausibilityGate` holds back a fix further ahead than planned speed × 1.8 × elapsed time + 15 m,
    with a best-accuracy GPS burst until two agreeing rechecks confirm it. A trusted Doppler speed raises
    the limit, and a recheck lasts at most 10 s (PR #45). Guidance drops fixes older than 10 s, such as
    CoreLocation's cached first fix (#47, PR #48), and fixes more than 10 s in the future, which would
    freeze the gate until the clock caught up (#49, PR #50). If the device clock jumps back mid-session,
    the gate starts afresh as for a first fix (#51, PR #52). It does the same after a forward jump, which
    it spots when fix timestamps outrun a monotonic clock by more than 20 s (#53, PR #54). The 10 s
    recheck cap runs on the same monotonic clock, so a smaller clock step cannot shorten it (#55, PR #56).
    `iOSRouteGuidance.currentDate` and `currentMonotonicTime` are the clock seams the tests use.
  - Android port of the gate: `docs/TODO/Android/gps-fix-plausibility.md`. Android does not project fixes
    onto the route, so the leg choice does not apply there.
- **Fixes without a valid altitude** are handled the same way on all three recording platforms. A fix
  without one stores the last valid altitude, the first valid altitude backfills the points before it, and
  such fixes add nothing to gain or loss. Android: `resolveTrackAltitude` (#59, PR #62). iOS and watchOS:
  `Shared/Models/TrackAltitude.swift` (`verticalAccuracy < 0`; #63, PR #64). Waypoints store no altitude
  for such a fix: Apple `Waypoint.fromLocation`, Android `waypointAltitude` (#65, PR #67).
- **Android ids are never reused** (#95, not reproducible). Every path that creates a planned route, hike
  or waypoint uses a fresh UUID, the community download included (`CommunityRouteConverter`, pinned by
  its test). So a re-added item never meets the old copy's tombstone, and Apple's #94 fix is not needed.
  A future import that keeps the sender's UUID (P2P, GPX) would need it.
- **Waypoint categories** are stored as the shared raw value (`waterSource`) on all platforms. Android's
  Room DB v2 migrates v1 rows that held the enum name. Read stored strings with
  `WaypointCategory.fromStored`, which accepts both forms (#61).
- **Last PRs:** #167 (Apple and Android #165, #166), #164 (Apple and Android #161, #162), #163 (Apple and Android
  #157), #160 (Apple and Android #153), #156 (Android region download map), #155 (Apple and Android #150), #152
  (Apple and Android #145), #148 (incomplete regions, Apple #141), #146 (Apple and Android #137), #144 (Apple and
  Android #142), #143 (Apple #140), #138 (Apple #135), #136 (Android #122), #134 (Android #129), #131 (Apple #125),
  #127 (Android #123), #119 (Android shared tile lookup), #118 (Android parallel tile download), #116 (#115), #114
  (#112, #113), #111 (#110, #105 part 3), #109 (#107), #108 (Android #102), #106 (#104, #105 parts 1–2), #103
  (Android #77, Apple #80), #101 (Android #100), #99 (Android #72), #97 (Apple #84, #86), #96 (Android #95), #94
  (Apple #91, #93), #92 (Apple #89), #88 (Apple #85), #83 (Apple #78, #81), #79 (Apple #75), #76 (Android #74), #73
  (Android #68), #70 (#61 plus Android sync of saved routes and waypoints; fixes #69), #67 (Android waypoint
  altitude, #65), #64 (Apple invalid altitudes, #63).
- **User manuals** for all four platforms are in `docs/user/` (commit `0913fe4`).

## Baseline (checked 2027-01-02; Xcode 27.3)

| Gate | Command (see `.claude/skills/nextsession/SKILL.md`) | Result |
|---|---|---|
| iOS tests (`OpenHikerTests`) | `xcodebuild test … -scheme OpenHiker` on `iPhone 17,OS=27.0` | **270/270 pass** (2027-01-02) |
| watchOS build | `… -scheme 'OpenHiker Watch App'` on `Apple Watch Ultra 3 (49mm),OS=26.5` | builds (2027-01-02) |
| macOS build | `… -scheme 'OpenHiker macOS' -destination 'platform=macOS'` | builds (2027-01-02) |
| Android tests | `cd OpenHikerAndroid && ./gradlew test --continue` | all pass (`:core` 365/365, `:app` 406/406 per variant; 2027-01-02) |

The older destinations (iPhone 16 Pro, Apple Watch Ultra 2) only have old runtimes installed (iOS 18.4, watchOS
11.x), and the iPhone 16 Pro run failed to find a destination (exit 70). CLAUDE.md and the skills now pin current
runtimes: `iPhone 17,OS=27.0` and `Apple Watch Ultra 3 (49mm),OS=26.5` (watchOS 27.0 has only an Ultra 4).

After an Xcode update, run `sudo xcodebuild -runFirstLaunch` once. Until then every simulator destination
fails with exit 70 ("CoreSimulator is out of date"), while `-destination 'generic/platform=iOS Simulator'`
still compiles. The first test run after it can fail with "Unable to boot the Simulator"; run it again.

If the iOS tests fail with "Simulator device failed to launch com.openhiker.ios" (no such process), add
`-parallel-testing-enabled NO`. Xcode otherwise boots several clones of the simulator, which can overload the
machine; on one simulator the whole suite takes 25 s.

## In flight

### CloudKit schema not yet in Production

The `recordName` QUERYABLE indexes (`SavedRoute`, `Waypoint`, `PlannedRoute`) were added in the CloudKit
Console on 2026-11-21, in Development only. The new `DeletedRecord` type (#91) needs the same index: delete
one item from a Development build so CloudKit creates the type, then add the index. Until then, sync shows
"Deletions from other devices: … not marked queryable". Before the first TestFlight or App Store build, run
Schema → Deploy Schema Changes… (details in `docs/developer/QUICKSTART.md`, "iCloud sync").

### Device check after PR #40 (merged 2026-11-13)

PR #40 moved the Info.plist usage strings into `INFOPLIST_KEY_*` build settings, dropped the unused iOS
background modes (`processing`, `fetch`) and the watchOS HealthKit background-delivery entitlement, and shared
all three Apple schemes. Add those capabilities back only together with code that uses them. The HealthKit
and WeatherKit framework build files kept Xcode-generated IDs (`6F81…`), not the `1B…` convention; harmless.

- **Still to do:** run the iOS app once on a device to confirm the location and HealthKit permission prompts
  still appear. On the same run, check #41 on device: simulate a route with an Xcode GPX file on iPhone and
  watch, and feel for the direction haptic about 30 m before each turn and a single arrival haptic. Repeat
  with a loop route and an out-and-back route (#44): no arrival at the start, arrival back at the trailhead.
  Start guidance while walking the return leg of an out-and-back (#46): it should follow the return leg.
  Then, on the outbound leg, turn back for 20 m: guidance should stay on the outbound leg. Watch
  the GPS indicator for the recheck burst. Check that it ends within a few seconds and does not get stuck
  on, which would drain the battery. Also log `speed` and `speedAccuracy` on the watch in low-power mode: the
  measured-speed safeguard needs `speedAccuracy` ≤ 2 m/s to apply.

### CI

- `ios.yml` (workflow "Apple") builds and tests scheme `OpenHiker`, and builds the watchOS app (generic
  simulator destination) and the macOS app, both with `CODE_SIGNING_ALLOWED=NO`. The iOS job was pinned to
  `macos-15` in PR #40 (`macos-latest`, Xcode 26.6, had no iOS simulator runtime); the watchOS and macOS
  jobs use the same runner. CI's Xcode (16.4) is older than the local one.
- `android.yml` runs `./gradlew test --continue` on `ubuntu-latest` with Temurin JDK 21 (`:core` needs a
  21 toolchain).
- `codeql.yml` is disabled for inactivity (last run 2026-04-14). Re-enable it with
  `gh workflow enable codeql.yml` if code scanning is wanted.
- `swift.yml` was deleted in PR #40: it ran `swift build` with no `Package.swift` and failed on every run.

## Open GitHub issues

- #117: Android: the read-failure branches in `SettingsViewModel` and `SyncWorker` have no tests.
- #120: Android: the MBTiles on-disk contract and `onlineStates` have no tests. Needs a decision: Robolectric
  in the JVM tests, or instrumented tests in CI (also unblocks #71).
- #121: Android map screen: the download sheet closes when a download ends, so a failure or the
  missing-tiles note is seen only when the sheet is opened again.
- #124: Android: check on an emulator whether MapLibre's ambient cache keeps region-supplied tiles for good.
- #126: Android: rebuild the region list from the region files when it cannot be read.
- #128: Android regions: the map does not report an unreadable region list, and the error card on the
  Regions tab cannot be retried or dismissed.
- #130: Apple: an unreadable region list has no way out (rebuild it from the region files, as #126), a
  failed save leaves an unlisted `.mbtiles` file, and the maps do not report the unreadable list (as #128).
- #132: Apple: failures that are only printed in the watch's receive handlers (a received region or
  routing database that cannot be stored), `RegionStorage` (`try?` on the folder, the file size and the
  UUID) and `WatchConnectivityManager` ("MBTiles file not found"); the watch offers Rename on regions it
  does not store.
- #133: watchOS: `WatchConnectivityReceiver`'s region list handling has no tests (no watchOS test target).
- #139: iOS: a region download stops while the phone is locked. Needs a check on a real iPhone.
- #147: Android and Apple: routing data that could not be built during a download is never tried again, and a
  download the system kills midway is on no list.
- #149: Android and Apple region completion: refused tiles are asked for again as long as others are pending,
  and a temporary 403 counts as final. Needs a decision: a table of refused tiles in the region's MBTiles file
  changes the file that is also sent to the watch and to other devices.
- #151: Android region download: an expired cached copy hides the server's 429 or 5xx and counts as delivered.
- #154: Apple region completion: with a full disk, each attempt fetches tiles it cannot keep. A check of the free
  space needs a privacy manifest (`PrivacyInfo.xcprivacy`), which the project does not have.
- #158: Android: the privacy policy and store text leave out most network services.
- #159: Android region download screen: too little map in landscape.
- #23: Android service and ViewModel test coverage. Pattern for a ViewModel whose collaborators need a
  Context: an `internal` constructor that takes their flows and functions, and an `@Inject` constructor
  that passes them in (`SyncStatusViewModel`, tested in `SyncStatusViewModelTest`). Register test
  ViewModels with `testutil/ViewModelScopes` and call `cancelAndJoinAll()` before `Dispatchers.resetMain()`,
  or IO work that resumes on Main fails a later test.
- #71: Android `WaypointDatabase.MIGRATION_1_2` has no `MigrationTestHelper` test (needs `room-testing`).
- #82: Apple planned-route `try?` save/delete, and watch-requested transfers that skip routes silently.
  Also: the watch is told only when the iPhone cannot read its region list (it then stops waiting, without
  showing why); a download that fails later leaves `isTileRequestPending` set. Failed file moves in the
  watch's receive handlers are only printed (#132).
- #90: Apple iCloud records that cannot be read never heal, and a failed local write during a pull hides
  them.
- #98: Apple iCloud force-pushes every record on each sync while a subscription or record type is missing
  (for example no planned routes in a Development container); `setupSubscriptions` has no unit test.
- #66: watchOS `TrackCompression.decode` resets `verticalAccuracy` to 0, so restored placeholder altitudes
  look valid. Latent: `LocationManager.restoreTrackState` has no callers.
- Android pure functions under test sit top-level and `internal` next to their callers (for example
  `calculateAverageSpeed` in `PDFExporter.kt`, `pausedMsAfterResume` in `HikeTrackingService.kt`).

## Known stubs

- **Community route upload** needs a real GitHub bot token on both platforms
  (`Shared/Services/GitHubRouteService.swift:175`, placeholder bytes;
  `OpenHikerAndroid/.../community/GitHubRouteService.kt:544`, empty `OBFUSCATED_TOKEN`).
