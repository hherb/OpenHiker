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

    /// When the pause a map server asked for ends, or `nil` if none asked for one.
    private var serverPauseEnd: ContinuousClock.Instant?

    /// When opening the app may start an attempt at once again after a map server failed for
    /// tile after tile or asked for a pause, however short (#161), or `nil` if none did. Unlike
    /// the pause itself it does not keep an attempt that runs from trying the other regions: the
    /// server may fail for the tiles of one region only.
    private var serverRestEnd: ContinuousClock.Instant?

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
    /// alone. A pause the server asked for since the app was started is waited out, and so is
    /// what is left of ``retryInterval`` since a server failed for tile after tile (#153) or
    /// asked for a pause (#161).
    ///
    /// - Parameter delay: Seconds to wait before the first attempt.
    func start(after delay: TimeInterval = 0) {
        guard !isCompleting else { return }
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
        leaveServerAlone(for: download.serverWait, failed: download.serverFailed)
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

    /// Remembers to leave the server alone when a download failed because of it.
    ///
    /// - Parameter error: What ``TileDownloader/downloadRegion(_:server:progress:)`` threw.
    func downloadFailed(_ error: Error) {
        if case TileDownloadError.noTiles(_, _, let serverWait, let serverFailed) = error {
            leaveServerAlone(for: serverWait, failed: serverFailed)
        }
    }

    /// Remembers how long the server is to be left alone. A pause or a failure also starts the
    /// rest (``serverRestEnd``).
    ///
    /// - Parameters:
    ///   - wait: The pause that ended the requests, in seconds, or 0 if none did. One that
    ///     already lasts longer is kept.
    ///   - failed: Whether the server failed for tile after tile.
    private func leaveServerAlone(for wait: TimeInterval, failed: Bool) {
        if failed || wait > 0 { serverRestEnd = now() + .seconds(Self.retryInterval) }
        guard wait > serverPauseLeft else { return }
        serverPauseEnd = now() + .seconds(wait)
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
                storage.completionProblems[region.id] = download.pendingCause.flatMap(saved.missingTilesNote(cause:))
                print("Region \(region.id): \(download.storedTiles) of \(download.totalTiles) tiles, "
                    + "\(download.pendingTiles) to go. \(download.failure?.cause ?? "")")
                if mayBeNew && download.pendingTiles == 0 { onCompleted(saved) }
            } catch {
                print("Region \(region.id) could not be completed: \(error.localizedDescription)")
                storage.completionProblems[region.id] = Self.problem(error)
            }
        }
        if serverPauseLeft > 0 {
            print("A map server asked for a pause: the incomplete regions wait another \(Int(serverPauseLeft)) s")
        }
    }
}
