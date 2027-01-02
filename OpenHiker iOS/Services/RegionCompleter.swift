// Copyright (C) 2024-2026 Dr Horst Herb
//
// This file is part of OpenHiker.
//
// OpenHiker is free software: you can redistribute it and/or modify
// it under the terms of the GNU Affero General Public License as published
// by the Free Software Foundation, either version 3 of the License, or
// (at your option) any later version.
//
// OpenHiker is distributed in the hope that it will be useful,
// but WITHOUT ANY WARRANTY; without even the implied warranty of
// MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the
// GNU Affero General Public License for more details.
//
// You should have received a copy of the GNU Affero General Public License
// along with OpenHiker. If not, see <https://www.gnu.org/licenses/>.

import Foundation
import SQLite3

/// Gets the map tiles that are missing from downloaded regions, until none is left.
///
/// A download on a poor connection is kept with the tiles it got. While the app is open, this
/// class goes over all incomplete regions, adds what it can, and tries again every
/// ``retryInterval`` seconds. A region keeps its id, its name and its place in the list. The
/// app calls ``start(after:)`` whenever it comes to the foreground.
///
/// Android does the same in a background worker (`RegionCompletionWorker`).
@MainActor
final class RegionCompleter {
    /// The instance the app uses. On iOS it sends a completed region to the watch.
    static let shared: RegionCompleter = {
        let downloader = TileDownloader()
        return RegionCompleter(
            storage: .shared,
            complete: { try await downloader.completeRegion($0, fileURL: $1) },
            onCompleted: { region in
                #if os(iOS)
                WatchConnectivityManager.shared.transferMBTilesFile(
                    at: RegionStorage.shared.mbtilesURL(for: region), metadata: RegionMetadata(from: region)
                )
                #endif
            }
        )
    }()

    /// Seconds between two attempts. Also how long opening the app leaves a server alone that
    /// failed for tile after tile or ended the requests by asking for a pause.
    static let retryInterval: TimeInterval = 15 * 60

    /// Longest pause of a map server that is remembered, in seconds: 5 hours (#166). A server
    /// that asks for more, by mistake or on purpose, would else keep all regions from being
    /// completed until the app ends. Android's background work waits as long at most between
    /// two attempts, and remembers no more either (`ServerRest`).
    static let maxServerPause: TimeInterval = 5 * 60 * 60

    /// Why a region was not tried while a pause lasts, for the region list (#166). Another
    /// region's server may have asked for it. Android has the same text.
    static let pauseCause = "A map server asked for a pause."

    /// Holds the regions and their files.
    private let storage: RegionStorage

    /// Fetches the missing tiles of a region whose file is given.
    private let complete: (Region, URL) async throws -> RegionTileDownload

    /// Called with a region that has no tile left to get: each missing one arrived or was
    /// refused for good.
    private let onCompleted: (Region) -> Void

    /// Waits the given number of seconds before an attempt.
    private let sleep: (TimeInterval) async throws -> Void

    /// The clock that measures how long a server is to be left alone.
    private let now: () -> ContinuousClock.Instant

    /// Waits for the next attempt and makes it, again and again.
    private var attempts: Task<Void, Never>?

    /// Whether an attempt is being made now.
    private var isCompleting = false

    /// When the pause a map server asked for ends, ``maxServerPause`` from when it was asked for
    /// at the latest, or `nil` if none asked for one.
    private var serverPauseEnd: ContinuousClock.Instant?

    /// When opening the app may start an attempt at once again after a map server failed for
    /// tile after tile or asked for a pause, however short (#161), or `nil` if none did. Unlike
    /// the pause itself it does not keep an attempt that runs from trying the other regions: the
    /// server may fail for the tiles of one region only.
    private var serverRestEnd: ContinuousClock.Instant?

    /// The regions whose last attempt met a problem on this device (``problem(_:)``). The user
    /// has to solve it, so the note about a pause does not replace it.
    private var regionsWithDeviceProblem: Set<UUID> = []

    /// Creates a completer. The app uses ``shared``; tests pass their own values.
    ///
    /// - Parameters:
    ///   - storage: Holds the regions and their files.
    ///   - complete: Fetches the missing tiles of a region whose file is given.
    ///   - sleep: Waits the given number of seconds before an attempt.
    ///   - now: The clock that measures how long a server is to be left alone.
    ///   - onCompleted: Called with a region that has no tile left to get.
    init(
        storage: RegionStorage,
        complete: @escaping (Region, URL) async throws -> RegionTileDownload,
        sleep: @escaping (TimeInterval) async throws -> Void = { try await Task.sleep(for: .seconds($0)) },
        now: @escaping () -> ContinuousClock.Instant = { .now },
        onCompleted: @escaping (Region) -> Void
    ) {
        self.storage = storage
        self.complete = complete
        self.sleep = sleep
        self.now = now
        self.onCompleted = onCompleted
    }

    /// The regions that may lack tiles the server can still deliver. A region whose file is
    /// gone is not among them.
    private var incompleteRegions: [Region] {
        storage.regions.filter {
            $0.pendingTiles != 0
                && FileManager.default.fileExists(atPath: storage.mbtilesURL(for: $0).path)
        }
    }

    /// How many seconds a map server still wants to be left alone.
    private var serverPauseLeft: TimeInterval { secondsLeft(until: serverPauseEnd) }

    /// How many seconds from now until `end`; 0 if it is over or `nil`.
    private func secondsLeft(until end: ContinuousClock.Instant?) -> TimeInterval {
        guard let end else { return 0 }
        return max(0, now().duration(to: end) / .seconds(1))
    }

    /// Makes an attempt to complete the regions, and more until no tile is left to get.
    ///
    /// It replaces the attempt that is being waited for. An attempt that runs already is left
    /// alone. A pause the server asked for since the app was started is waited out, for
    /// ``maxServerPause`` at most, and so is what is left of ``retryInterval`` since a server
    /// failed for tile after tile (#153) or asked for a pause (#161). The region list names a
    /// pause that lasts (#166).
    ///
    /// - Parameter delay: Seconds to wait before the first attempt.
    func start(after delay: TimeInterval = 0) {
        guard !isCompleting else { return }
        notePause() // Also for a region that a download added to the list during the pause
        attempts?.cancel()
        attempts = Task {
            var wait = max(delay, serverPauseLeft, secondsLeft(until: serverRestEnd))
            if wait > delay { print("The map server is left alone for another \(Int(wait)) s") }
            repeat {
                do {
                    if wait > 0 { try await sleep(wait) }
                    try Task.checkCancellation()
                } catch {
                    return // Replaced by a newer start
                }
                await completeRegions()
                wait = max(Self.retryInterval, serverPauseLeft)
            } while !incompleteRegions.isEmpty
        }
    }

    /// Remembers to leave the server alone if it gave a reason to. To be called as soon as the
    /// tiles are fetched: the user may return to the app while the routing data is built.
    ///
    /// - Parameter download: What ``TileDownloader`` returned.
    func tilesFetched(_ download: RegionTileDownload) {
        leaveServerAlone(
            for: max(download.serverWait, download.pauseLeft),
            rest: download.serverWait > 0 || download.serverFailed
        )
    }

    /// Plans an attempt if a download left tiles missing. Not at once: the server or the
    /// network just gave a reason to stop.
    ///
    /// - Parameter download: The download that ended. Its region is on the list, and
    ///   ``tilesFetched(_:)`` was called for it.
    func downloadEnded(_ download: RegionTileDownload) {
        guard download.pendingTiles > 0 else { return }
        start(after: Self.retryInterval)
    }

    /// Remembers how long the server is to be left alone, and tells the user if it asked for a
    /// pause.
    ///
    /// ``TileDownloader`` calls it when a download or an attempt ends by a throw, such as a
    /// cancel, no tile at all or a failed write: such a one returns no result for
    /// ``tilesFetched(_:)`` (#165).
    ///
    /// - Parameters:
    ///   - wait: How long to leave it alone because of a pause, in seconds, or 0 if there is none.
    ///     One that already lasts longer is kept, and no more than ``maxServerPause`` is
    ///     remembered.
    ///   - rest: Whether the server ended the requests, by a pause or by failing for tile after
    ///     tile. That starts the rest (``serverRestEnd``).
    func leaveServerAlone(for wait: TimeInterval, rest: Bool) {
        if rest { serverRestEnd = now() + .seconds(Self.retryInterval) }
        let wait = min(wait, Self.maxServerPause)
        guard wait > serverPauseLeft else { return }
        serverPauseEnd = now() + .seconds(wait)
        notePause()
    }

    /// Says in the region list that a server's pause keeps the incomplete regions from being
    /// completed (#166), if one lasts. Without this the list would go on naming the reason of a
    /// region's own last attempt.
    private func notePause() {
        guard serverPauseLeft > 0 else { return }
        for region in incompleteRegions where !regionsWithDeviceProblem.contains(region.id) {
            guard let note = region.missingTilesNote(cause: Self.pauseCause) else { continue }
            storage.completionProblems[region.id] = note
        }
    }

    /// Tells the user why a region could not be completed and what to do about it (#150).
    /// Android has the same texts (`completionProblem`).
    ///
    /// - Parameter error: What an attempt threw. The network and the server are never the
    ///   reason: ``TileDownloader/completeRegion(_:fileURL:)`` reports those in its result.
    static func problem(_ error: Error) -> String {
        switch error {
        case CocoaError.fileWriteOutOfSpace, POSIXError.ENOSPC, TileStoreError.databaseError(_, code: SQLITE_FULL):
            return "The missing map tiles cannot be added because the storage is full. "
                + "Free some space, and OpenHiker tries again."
        case TileStoreError.fileNotFound:
            return "The map file of this region is missing. Delete the region and download it again."
        // SQLITE_ERROR: the file is a database without the table of tiles, such as an empty file
        case TileStoreError.databaseError(_, code: SQLITE_CORRUPT),
             TileStoreError.databaseError(_, code: SQLITE_NOTADB),
             TileStoreError.databaseError(_, code: SQLITE_ERROR):
            return "The map file of this region is damaged. Delete the region and download it again."
        default:
            return "The missing map tiles could not be added. OpenHiker tries again later. "
                + "(\(error.localizedDescription))"
        }
    }

    /// Makes one attempt to complete each region. A failure is logged, kept for the region
    /// list and does not stop the others; the next attempt tries that region again. Why tiles
    /// are still pending is kept for the list too (#162). Once a server asks for a pause, the
    /// regions after it wait for the next attempt.
    private func completeRegions() async {
        isCompleting = true
        defer { isCompleting = false }
        storage.loadRegions()
        for region in storage.regions where region.pendingTiles != 0 && serverPauseLeft == 0 {
            let fileURL = storage.mbtilesURL(for: region)
            do {
                guard FileManager.default.fileExists(atPath: fileURL.path) else {
                    throw TileStoreError.fileNotFound(fileURL.path)
                }
                let download = try await complete(region, fileURL)
                tilesFetched(download)
                // An earlier attempt may have put the file in place and failed to record it
                let mayBeNew = download.fileURL != fileURL || region.pendingTiles != nil
                guard let saved = try storage.saveCompletedTiles(download, for: region.id) else { continue }
                regionsWithDeviceProblem.remove(region.id)
                storage.completionProblems[region.id] = download.pendingCause.flatMap(saved.missingTilesNote(cause:))
                print("Region \(region.id): \(download.storedTiles) of \(download.totalTiles) tiles, "
                    + "\(download.pendingTiles) to go. \(download.failure?.cause ?? "")")
                if mayBeNew && download.pendingTiles == 0 { onCompleted(saved) }
            } catch {
                print("Region \(region.id) could not be completed: \(error.localizedDescription)")
                regionsWithDeviceProblem.insert(region.id)
                storage.completionProblems[region.id] = Self.problem(error)
            }
        }
        if serverPauseLeft > 0 {
            print("A map server asked for a pause: the incomplete regions wait another \(Int(serverPauseLeft)) s")
        }
    }
}
