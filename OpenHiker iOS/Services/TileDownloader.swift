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
#if canImport(UIKit)
import UIKit
#elseif canImport(AppKit)
import AppKit
#endif

/// A region's tiles, downloaded by ``TileDownloader`` and written to an MBTiles file.
struct RegionTileDownload: Sendable {
    /// The MBTiles file.
    let fileURL: URL
    /// How many tiles the region has.
    let totalTiles: Int
    /// How many of them are in the file.
    let storedTiles: Int
    /// Why tiles are missing and what to do about it, for the user. `nil` if none is missing.
    let missingTilesReason: String?

    /// Tells the user how many tiles are missing and why, or `nil` if the file holds them all.
    var missingTilesNote: String? {
        guard storedTiles < totalTiles else { return nil }
        let count = "\(totalTiles - storedTiles) of \(totalTiles) map tiles could not be downloaded."
        return [count, missingTilesReason].compactMap { $0 }.joined(separator: " ")
    }
}

/// Why ``TileDownloader`` could not download a region, apart from network and file errors.
enum TileDownloadError: Error, LocalizedError {
    /// The server delivered none of the region's tiles. `reason` tells the user why.
    case noTiles(total: Int, reason: String)

    /// The sentence shown to the user in the "Download Failed" alert.
    var errorDescription: String? {
        switch self {
        case .noTiles(let total, let reason):
            return "None of the \(total) map tiles could be downloaded. \(reason)"
        }
    }
}

/// Downloads map tiles from OpenStreetMap-compatible tile servers and packages them
/// into MBTiles (SQLite) databases for offline use on Apple Watch.
///
/// This is a Swift Actor ensuring thread-safe concurrent downloads. It uses subdomain
/// rotation (where supported) to distribute requests across multiple hosts, increasing
/// effective concurrency beyond URLSession's per-host limit. Individual network requests
/// are throttled to ~20/sec to stay polite to tile servers, while cache hits proceed
/// at full speed with no throttling.
///
/// ## Download flow
/// 1. Calculate required tiles from the bounding box and zoom levels
/// 2. Create an MBTiles database via ``WritableTileStore``
/// 3. Download tiles in batches of 150, checking the local cache first
/// 4. Try a failed tile again if the answer may change (see
///    ``tileRetryDelay(attempt:status:retryAfter:)``), else leave it out and count it. When
///    the server asks for a wait, all tiles wait
/// 5. Insert downloaded tiles into the MBTiles database
/// 6. Report progress via the callback after each tile that is stored
actor TileDownloader {
    /// The URL session configured for tile downloads with rate limiting.
    private let session: URLSession

    /// Local file cache directory for downloaded tiles, avoiding re-downloads.
    private let cacheDirectory: URL

    /// The folder that holds the `regions` folder.
    private let documentsDirectory: URL

    /// Waits the given number of seconds before a tile is asked for again.
    private let sleep: @Sendable (TimeInterval) async throws -> Void

    /// The clock that a pause the server asked for is measured with.
    private let now: @Sendable () -> ContinuousClock.Instant

    /// Supported tile server configurations.
    ///
    /// Each server provides URL templates for tile retrieval (with subdomain rotation
    /// where supported) and an attribution string to comply with the server's usage policy.
    enum TileServer: String, CaseIterable {
        case osmStandard = "OpenStreetMap"
        case osmTopo = "OpenTopoMap"
        case cyclosm = "CyclOSM"

        /// Available subdomains for load distribution.
        /// Servers that support multiple subdomains allow higher effective concurrency
        /// since URLSession limits connections per host, not per server.
        private var subdomains: [String] {
            switch self {
            case .osmStandard:
                return ["tile.openstreetmap.org"]
            case .osmTopo:
                return ["a.tile.opentopomap.org", "b.tile.opentopomap.org", "c.tile.opentopomap.org"]
            case .cyclosm:
                return [
                    "a.tile-cyclosm.openstreetmap.fr",
                    "b.tile-cyclosm.openstreetmap.fr",
                    "c.tile-cyclosm.openstreetmap.fr"
                ]
            }
        }

        /// Returns a tile URL for the given coordinate, rotating across subdomains
        /// to distribute load and increase effective concurrent connections.
        /// Uses a deterministic hash so the same tile always maps to the same subdomain.
        func tileURL(for tile: TileCoordinate) -> URL? {
            let subs = subdomains
            let index = abs(tile.x &+ tile.y) % subs.count
            let host = subs[index]
            let path: String
            switch self {
            case .osmStandard, .osmTopo:
                path = "/\(tile.z)/\(tile.x)/\(tile.y).png"
            case .cyclosm:
                path = "/cyclosm/\(tile.z)/\(tile.x)/\(tile.y).png"
            }
            return URL(string: "https://\(host)\(path)")
        }

        /// The URL template with `{z}`, `{x}`, `{y}` placeholders for zoom, column, and row.
        /// Kept for backward compatibility; prefer ``tileURL(for:)`` for new code.
        var urlTemplate: String {
            switch self {
            case .osmStandard:
                return "https://tile.openstreetmap.org/{z}/{x}/{y}.png"
            case .osmTopo:
                return "https://a.tile.opentopomap.org/{z}/{x}/{y}.png"
            case .cyclosm:
                return "https://a.tile-cyclosm.openstreetmap.fr/cyclosm/{z}/{x}/{y}.png"
            }
        }

        /// Attribution text required by the tile server's usage policy.
        var attribution: String {
            switch self {
            case .osmStandard:
                return "© OpenStreetMap contributors"
            case .osmTopo:
                return "© OpenStreetMap contributors, SRTM | © OpenTopoMap (CC-BY-SA)"
            case .cyclosm:
                return "© OpenStreetMap contributors, CyclOSM"
            }
        }
    }

    /// Minimum interval in nanoseconds between network requests to avoid overloading
    /// tile servers. At 50ms spacing, this allows ~20 tiles/sec sustained throughput.
    /// Cache hits bypass this throttle entirely.
    private static let minRequestIntervalNs: UInt64 = 50_000_000

    /// How many attempts a tile gets before it is given up, the first included.
    private static let maxTileAttempts = 4

    /// Wait after a tile's first failed attempt, in seconds. Doubles with each further attempt.
    private static let initialBackoff: TimeInterval = 2

    /// Longest wait before a tile's next attempt, in seconds. A tile that needs a longer one
    /// is given up.
    private static let maxRetryWait: TimeInterval = 60

    /// How many tiles of a batch must get no answer before the network counts as gone. One
    /// tile alone may be that tile's trouble, such as a tile the server is too slow to draw.
    private static let outageTileCount = 2

    /// How much longer than the session's resource timeout a failed request may seem to have
    /// taken before the app must have been suspended meanwhile.
    private static let suspensionSlack: Duration = .seconds(60)

    /// Longest wait, in minutes, that is named to the user (a day). A longer one is just "later".
    private static let maxNamedWaitMinutes: Double = 24 * 60

    /// The HTTP statuses of a successful answer (2xx).
    private static let httpSuccess = 200...299

    /// HTTP 408 Request Timeout: the server gave up waiting for the request.
    private static let httpRequestTimeout = 408

    /// HTTP 429 Too Many Requests: the server asks the client to slow down.
    private static let httpTooManyRequests = 429

    /// First HTTP status of the server-error range (5xx).
    private static let httpServerErrorMin = 500

    /// The eight bytes every PNG file starts with.
    private static let pngSignature = Data([0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A])

    /// How a `Content-Type` that names an image starts, in lower case.
    private static let imageContentTypePrefix = "image/"

    /// Reads the date form of `Retry-After`, such as "Thu, 01 Jan 1970 00:01:30 GMT".
    private static let httpDateFormatter: DateFormatter = {
        let formatter = DateFormatter()
        formatter.locale = Locale(identifier: "en_US_POSIX")
        formatter.timeZone = TimeZone(identifier: "GMT")
        formatter.dateFormat = "EEE, dd MMM yyyy HH:mm:ss zzz"
        return formatter
    }()

    /// The instant at which the next network request is allowed to fire.
    ///
    /// Used as a reservation cursor for per-request rate limiting: each caller
    /// advances it by ``minRequestIntervalNs`` *before* suspending, so concurrent
    /// callers stagger onto distinct slots rather than all reading a stale value.
    private var nextRequestSlot: ContinuousClock.Instant = .now

    /// The session configuration for tile requests.
    ///
    /// - Maximum 6 connections per host (up to 18 effective with 3-subdomain rotation)
    /// - 30-second request timeout, 300-second resource timeout. Without a connection a
    ///   request waits for one until the resource timeout.
    /// - A User-Agent header identifying this app (required by OSM tile usage policy)
    /// - No HTTP cache: the retry of an empty tile must reach the server, and the tiles are
    ///   kept in `TileCache` anyway
    static func makeSessionConfiguration() -> URLSessionConfiguration {
        let config = URLSessionConfiguration.default
        config.httpMaximumConnectionsPerHost = 6
        config.timeoutIntervalForRequest = 30
        config.timeoutIntervalForResource = 300
        config.waitsForConnectivity = true
        config.urlCache = nil

        // Set a proper User-Agent as required by OSM tile usage policy
        #if os(macOS)
        let userAgent = "OpenHiker/1.0 (macOS; hiking navigation app)"
        #else
        let userAgent = "OpenHiker/1.0 (iOS; hiking navigation app)"
        #endif
        config.httpAdditionalHeaders = [
            "User-Agent": userAgent
        ]
        return config
    }

    /// Creates a tile downloader. The app uses the defaults; tests pass their own values.
    ///
    /// - Parameters:
    ///   - configuration: Configuration of the URL session for the tile requests.
    ///   - documentsDirectory: The folder that holds the `regions` folder.
    ///   - cachesDirectory: The folder that holds the `TileCache` folder.
    ///   - sleep: Waits the given number of seconds before a tile is asked for again.
    ///   - now: The clock that a pause the server asked for is measured with.
    init(
        configuration: URLSessionConfiguration = TileDownloader.makeSessionConfiguration(),
        documentsDirectory: URL = FileManager.default.urls(for: .documentDirectory, in: .userDomainMask).first!,
        cachesDirectory: URL = FileManager.default.urls(for: .cachesDirectory, in: .userDomainMask).first!,
        sleep: @escaping @Sendable (TimeInterval) async throws -> Void = { try await Task.sleep(for: .seconds($0)) },
        now: @escaping @Sendable () -> ContinuousClock.Instant = { .now }
    ) {
        self.session = URLSession(configuration: configuration)
        self.documentsDirectory = documentsDirectory
        self.cacheDirectory = cachesDirectory.appendingPathComponent("TileCache", isDirectory: true)
        self.sleep = sleep
        self.now = now
    }

    /// Whether a tile request that failed may turn out differently next time.
    ///
    /// True for a request that got no answer (a network error), a 2xx answer without a tile
    /// image (see ``isTileImage(_:contentType:)``), 408, 429 and every 5xx. Any other status
    /// is the server's final word, for example 404 for a zoom level it does not offer. Asking
    /// again would only add load.
    ///
    /// - Parameter status: HTTP status of the answer, or `nil` if the request got no answer.
    private static func mayChange(_ status: Int?) -> Bool {
        guard let status else { return true }
        return httpSuccess.contains(status) || status == httpRequestTimeout
            || status == httpTooManyRequests || status >= httpServerErrorMin
    }

    /// Whether the server asks for fewer requests: it answered 429, or it named a wait in
    /// `Retry-After`. That concerns the whole download, not just the tile (#137).
    ///
    /// - Parameters:
    ///   - status: HTTP status of the answer, or `nil` if the request got no answer.
    ///   - retryAfter: The wait the server asked for in seconds, or `nil` if it named none.
    private static func asksForPause(status: Int?, retryAfter: TimeInterval?) -> Bool {
        status == httpTooManyRequests || (retryAfter != nil && mayChange(status))
    }

    /// Tells the user why tiles are missing and what to do about it. Same texts as Android's
    /// `tileFailureReason`.
    ///
    /// - Parameters:
    ///   - status: HTTP status of the last answer, or `nil` if the request got no answer.
    ///   - retryAfter: The wait the server asked for in seconds, or `nil` if it named none.
    /// - Returns: One or two sentences that follow "… map tiles could not be downloaded."
    static func failureReason(status: Int?, retryAfter: TimeInterval?) -> String {
        guard let status else {
            return "The map server could not be reached. Check the internet connection and try again."
        }
        if asksForPause(status: status, retryAfter: retryAfter) {
            let minutes = ((retryAfter ?? 0) / 60).rounded(.up)
            let time = (1...maxNamedWaitMinutes).contains(minutes) ? "in about \(Int(minutes)) min" : "later"
            return "The map server asked for a pause. Try again \(time)."
        }
        if httpSuccess.contains(status) {
            return "The map server did not send a map image. Try again later."
        }
        if mayChange(status) {
            return "The map server has a problem (HTTP \(status)). Try again later."
        }
        return "The map server does not provide them (HTTP \(status)). "
            + "Choose a lower maximum zoom or another map source."
    }

    /// Decides whether a tile request that failed is tried again, and after how long.
    ///
    /// Same policy as Android's `tileRetryDelayMs` (#122): only a request that may turn out
    /// differently is tried again (see ``mayChange(_:)``).
    ///
    /// The wait doubles with each attempt, starting at ``initialBackoff``. A longer wait that
    /// the server asked for replaces it. A tile that would have to wait longer than
    /// ``maxRetryWait`` is given up, because it would hold up its whole batch.
    ///
    /// - Parameters:
    ///   - attempt: Zero-based number of the attempt that just failed.
    ///   - status: HTTP status of the answer, or `nil` if the request got no answer.
    ///   - retryAfter: The wait the server asked for in seconds, or `nil` if it named none.
    /// - Returns: Seconds to wait before the next attempt, or `nil` to give the tile up.
    static func tileRetryDelay(attempt: Int, status: Int?, retryAfter: TimeInterval?) -> TimeInterval? {
        guard attempt < maxTileAttempts - 1, mayChange(status) else { return nil }
        let wait = max(initialBackoff * pow(2, Double(attempt)), retryAfter ?? 0)
        return wait <= maxRetryWait ? wait : nil
    }

    /// Reads how long the server asks the client to wait from the `Retry-After` header, which
    /// holds either a number of seconds or an HTTP date.
    ///
    /// - Parameters:
    ///   - response: The server's answer.
    ///   - now: The current time, for the date form.
    /// - Returns: The wait in seconds, never negative, or `nil` if the header is missing or
    ///   cannot be read.
    static func retryAfter(in response: HTTPURLResponse, now: Date) -> TimeInterval? {
        guard let value = response.value(forHTTPHeaderField: "Retry-After") else { return nil }
        let wait = Int(value).map(TimeInterval.init)
            ?? httpDateFormatter.date(from: value)?.timeIntervalSince(now)
        return wait.map { max($0, 0) }
    }

    /// Whether the body of a successful answer is a tile image.
    ///
    /// A server or its CDN may send an error page with status 200. Stored as a tile, it would
    /// leave a hole in the map that never heals, because the tile cache does not expire
    /// (#142). So the body counts as a tile only if the server calls it an image, or if it
    /// starts like a PNG file, the format of all three tile servers. The second rule keeps
    /// the tiles of a server that sends no `Content-Type`. Same rule as Android's
    /// `isTileImage`.
    ///
    /// - Parameters:
    ///   - data: The body of the answer.
    ///   - contentType: The answer's `Content-Type` header, or `nil` if it has none.
    /// - Returns: `true` if the body may be stored as a tile. Always `false` for an empty body.
    static func isTileImage(_ data: Data, contentType: String?) -> Bool {
        guard !data.isEmpty else { return false }
        return contentType?.lowercased().hasPrefix(imageContentTypePrefix) == true
            || data.starts(with: pngSignature)
    }

    /// Whether a failed request waited for a connection until the session gave up.
    ///
    /// Without a connection a request waits for one until the session's resource timeout, so a
    /// request that took that long found none. One that seems to have taken much longer did
    /// not run all that time: the system had suspended the app, for example while the phone
    /// was locked, and the failure says nothing about the network.
    ///
    /// - Parameters:
    ///   - took: Time from the start of the request to its failure.
    ///   - resourceTimeout: Longest time the session lets one request take.
    /// - Returns: `true` if the request ended because no connection came.
    static func waitedForConnection(took: Duration, resourceTimeout: Duration) -> Bool {
        // shortcut: a suspension that ends within the slack still looks like an outage; keep
        // the app running during a download to close this (#139).
        took >= resourceTimeout && took < resourceTimeout + suspensionSlack
    }

    /// Downloads all tiles for a region and writes them into an MBTiles database.
    ///
    /// Tiles are downloaded zoom level by zoom level, in batches of 150 tiles each.
    /// Individual network requests are throttled to ~20/sec to avoid overloading tile
    /// servers, while cache hits proceed at full speed. Progress is reported after each tile
    /// that is stored.
    ///
    /// A tile the server does not deliver is left out of the file and counted. When the
    /// server wants no more requests (see ``fetchTile(from:for:)``), only cached tiles are
    /// added from then on.
    ///
    /// The download fails if it gets no tile at all, or if the network is gone: no request of
    /// a batch got an answer, and either ``outageTileCount`` tiles got none or one waited in
    /// vain for a connection. A download that fails or is cancelled deletes its file; the
    /// tiles it fetched stay in the cache, so the next download does not fetch them again.
    ///
    /// - Parameters:
    ///   - request: The ``RegionSelectionRequest`` specifying the area and zoom levels.
    ///   - server: The tile server to download from. Defaults to `.osmTopo`.
    ///   - progress: A callback invoked after each stored tile to report download progress.
    /// - Returns: The MBTiles file, how many of the region's tiles it holds, and why others
    ///   are missing.
    /// - Throws: ``TileDownloadError``, `CancellationError`, the `URLError` of a network
    ///   outage, or errors from file system operations and database writes.
    func downloadRegion(
        _ request: RegionSelectionRequest,
        server: TileServer = .osmTopo,
        progress: @escaping (RegionDownloadProgress) -> Void
    ) async throws -> RegionTileDownload {
        let regionId = UUID()
        let tileRanges = request.boundingBox.tileRanges(zoomLevels: request.zoomLevels)
        let totalTiles = tileRanges.reduce(0) { $0 + $1.tileCount }

        // Create output MBTiles file
        let regionsDir = documentsDirectory.appendingPathComponent("regions", isDirectory: true)
        try FileManager.default.createDirectory(at: regionsDir, withIntermediateDirectories: true)

        let mbtilesPath = regionsDir.appendingPathComponent("\(regionId.uuidString).mbtiles").path

        // Create MBTiles database
        let metadata: [String: String] = [
            "name": request.name,
            "format": "png",
            "minzoom": String(request.zoomLevels.lowerBound),
            "maxzoom": String(request.zoomLevels.upperBound),
            "bounds": "\(request.boundingBox.west),\(request.boundingBox.south),\(request.boundingBox.east),\(request.boundingBox.north)",
            "center": "\(request.boundingBox.center.longitude),\(request.boundingBox.center.latitude),\((request.zoomLevels.lowerBound + request.zoomLevels.upperBound) / 2)",
            "attribution": server.attribution
        ]

        let tileStore = try WritableTileStore(path: mbtilesPath, metadata: metadata)
        var isFinished = false
        defer {
            tileStore.close()
            if !isFinished { Self.deleteFile(atPath: mbtilesPath) }
        }

        let download = RegionDownload(
            regionId: regionId, totalTiles: totalTiles, zoom: request.zoomLevels.lowerBound, progress: progress
        )
        // How many tiles were given up for each reason
        var reasons: [String: Int] = [:]

        download.reportProgress(.downloading)

        // Download tiles zoom level by zoom level
        for tileRange in tileRanges {
            download.currentZoom = tileRange.zoom

            // Process tiles in batches. With 3 subdomains × 6 connections each,
            // up to 18 requests can be in flight simultaneously.
            let tiles = tileRange.allTiles()
            let batchSize = 150
            // Commit transactions every ~500 tiles to limit SQLite WAL journal
            // growth while still getting good bulk-insert performance.
            let commitInterval = 450
            var tilesSinceCommit = 0

            try tileStore.beginTransaction()

            for batch in tiles.chunked(into: batchSize) {
                // Whether the server answered any request of this batch, how many tiles got no
                // answer, the last error of such a tile, and whether one of them waited in
                // vain for a connection
                var serverAnswered = false
                var unansweredTiles = 0
                var networkError: Error?
                var waitedForConnection = false

                try await withThrowingTaskGroup(of: (TileCoordinate, TileOutcome).self) { group in
                    for tile in batch {
                        group.addTask {
                            (tile, try await self.downloadTile(tile, server: server, for: download))
                        }
                    }

                    for try await (tile, outcome) in group {
                        switch outcome {
                        case .refused(let reason):
                            serverAnswered = true
                            reasons[reason, default: 0] += 1
                        case .noAnswer(let error, let waited):
                            reasons[Self.failureReason(status: nil, retryAfter: nil), default: 0] += 1
                            unansweredTiles += 1
                            networkError = error
                            if waited { waitedForConnection = true }
                        case .tile(let data, let fromCache):
                            if !fromCache { serverAnswered = true }
                            try tileStore.insertTile(tile, data: data)
                            download.storedTiles += 1
                            tilesSinceCommit += 1

                            // Tiles asked for before a pause still arrive during it
                            download.reportProgress(pauseLeft(of: download) == nil ? .downloading : .waitingForServer)
                        }
                    }
                }

                // Cached tiles make no request that would notice a cancel
                try Task.checkCancellation()
                if let networkError, !serverAnswered,
                   waitedForConnection || unansweredTiles >= Self.outageTileCount {
                    throw networkError
                }

                // Periodic commit to keep WAL journal small
                if tilesSinceCommit >= commitInterval {
                    try tileStore.commitTransaction()
                    try tileStore.beginTransaction()
                    tilesSinceCommit = 0
                }
            }

            try tileStore.commitTransaction()
        }

        // The reason that ended the requests, else the most frequent one
        let reason = download.finalReason ?? reasons.max { $0.value < $1.value }?.key
        let result = RegionTileDownload(
            fileURL: URL(fileURLWithPath: mbtilesPath), totalTiles: totalTiles,
            storedTiles: download.storedTiles, missingTilesReason: reason
        )
        if let note = result.missingTilesNote { print("Region \(regionId): \(note)") }
        guard result.storedTiles > 0 else {
            throw TileDownloadError.noTiles(total: totalTiles, reason: reason ?? "")
        }
        isFinished = true

        download.reportProgress(.completed)
        return result
    }

    /// Deletes the file of a download that did not finish. Nothing lists such a file, so it
    /// would only take up space.
    private static func deleteFile(atPath path: String) {
        do {
            try FileManager.default.removeItem(atPath: path)
        } catch {
            print("Cannot delete the unfinished region file \(path): \(error.localizedDescription)")
        }
    }

    /// Enforces minimum spacing between network requests to avoid overloading tile servers.
    /// Cache hits do not call this method and proceed at full speed.
    private func throttleIfNeeded() async throws {
        // Reserve the next slot synchronously, while actor isolation is held and
        // before any suspension point. This advance is atomic per call, so N
        // concurrent callers claim N distinct, staggered slots. If we instead
        // recorded the timestamp *after* sleeping, suspended callers would all read
        // the same stale value and fire as a burst, defeating the throttle.
        let minInterval = Duration.nanoseconds(Self.minRequestIntervalNs)
        let now: ContinuousClock.Instant = .now
        let slot = max(now, nextRequestSlot)
        nextRequestSlot = slot + minInterval

        let waitUntilSlot = now.duration(to: slot)
        if waitUntilSlot > .zero {
            try await Task.sleep(for: waitUntilSlot)
        }
    }

    /// How many seconds the server's pause still lasts, or `nil` if there is none or if the
    /// server is not asked for tiles any more.
    private func pauseLeft(of download: RegionDownload) -> TimeInterval? {
        guard download.finalReason == nil, let end = download.pauseEnd else { return nil }
        let left = now().duration(to: end) / .seconds(1)
        return left > 0 ? left : nil
    }

    /// Holds back all tiles of `download` for the next `wait` seconds and tells the user. A
    /// pause that already lasts longer is kept.
    private func pause(_ download: RegionDownload, for wait: TimeInterval) {
        guard wait > pauseLeft(of: download) ?? 0 else { return }
        download.pauseEnd = now() + .seconds(wait)
        download.reportProgress(.waitingForServer)
    }

    /// Waits until a request for a tile of `download` may be sent: until the server's pause is
    /// over, and then for a slot of ``throttleIfNeeded()``. Returns at once when the server is
    /// not asked for tiles any more.
    private func waitForTurn(in download: RegionDownload) async throws {
        repeat {
            if let left = pauseLeft(of: download) { try await sleep(left) }
            guard download.finalReason == nil else { return }
            try await throttleIfNeeded()
            // A pause may have begun while this tile waited for its slot
        } while pauseLeft(of: download) != nil
    }

    /// What all tiles of one running download share.
    ///
    /// Only methods of the downloader use it, so its actor protects it; hence `@unchecked`.
    private final class RegionDownload: @unchecked Sendable {
        /// The region's id.
        let regionId: UUID
        /// How many tiles the region has.
        let totalTiles: Int
        /// Tells the caller about the progress.
        let progress: (RegionDownloadProgress) -> Void
        /// How many tiles are in the file so far.
        var storedTiles = 0
        /// The zoom level whose tiles are being downloaded.
        var currentZoom: Int
        /// How many tiles the server has delivered so far.
        var deliveredTiles = 0
        /// When the pause the server asked for ends, or `nil` if it never asked for one.
        var pauseEnd: ContinuousClock.Instant?
        /// Why the server is not asked for tiles any more, or `nil` while it is.
        var finalReason: String?

        /// Creates the state of a download that has no tiles yet.
        init(regionId: UUID, totalTiles: Int, zoom: Int, progress: @escaping (RegionDownloadProgress) -> Void) {
            self.regionId = regionId
            self.totalTiles = totalTiles
            self.currentZoom = zoom
            self.progress = progress
        }

        /// Tells the caller how far the download is.
        func reportProgress(_ status: RegionDownloadProgress.Status) {
            progress(RegionDownloadProgress(
                regionId: regionId,
                totalTiles: totalTiles,
                downloadedTiles: storedTiles,
                currentZoom: currentZoom,
                status: status
            ))
        }
    }

    /// What became of one tile of a region.
    private enum TileOutcome: Sendable {
        /// The tile's image data.
        case tile(Data, fromCache: Bool)
        /// Given up: the server answered, but not with a tile, or it was not asked. `reason`
        /// tells the user why.
        case refused(reason: String)
        /// Given up: no request for the tile got an answer. `waitedForConnection` tells whether
        /// the last one waited for a connection until the session gave up.
        case noAnswer(Error, waitedForConnection: Bool)
    }

    /// Gets a single tile from the local cache or else from the server.
    ///
    /// Cache hits return immediately without rate limiting. A tile from the server is added
    /// to the cache. An empty cache file counts as missing: older versions of the app stored
    /// empty answers there.
    ///
    /// - Parameters:
    ///   - tile: The ``TileCoordinate`` specifying zoom, column, and row.
    ///   - server: The ``TileServer`` to download from.
    ///   - download: The download the tile belongs to.
    /// - Returns: The tile, or why it was given up.
    /// - Throws: `CancellationError` if the download was cancelled.
    private func downloadTile(
        _ tile: TileCoordinate, server: TileServer, for download: RegionDownload
    ) async throws -> TileOutcome {
        let cacheFile = cacheDirectory
            .appendingPathComponent(server.rawValue)
            .appendingPathComponent("\(tile.z)")
            .appendingPathComponent("\(tile.x)")
            .appendingPathComponent("\(tile.y).png")

        if let cachedData = try? Data(contentsOf: cacheFile), !cachedData.isEmpty {
            return .tile(cachedData, fromCache: true)
        }

        // Build URL with subdomain rotation for load distribution
        guard let url = server.tileURL(for: tile) else {
            print("No URL for tile \(tile) of \(server.rawValue)")
            return .refused(reason: "The map source has no address for them.")
        }

        let outcome = try await fetchTile(from: url, for: download)
        if case .tile(let data, _) = outcome {
            do {
                try FileManager.default.createDirectory(
                    at: cacheFile.deletingLastPathComponent(),
                    withIntermediateDirectories: true
                )
                try data.write(to: cacheFile, options: .atomic)
            } catch {
                // The region still gets the tile; only the next download has to fetch it again
                print("Cannot cache tile \(url): \(error.localizedDescription)")
            }
        }
        return outcome
    }

    /// Fetches one tile from the server, trying again as
    /// ``tileRetryDelay(attempt:status:retryAfter:)`` allows.
    ///
    /// Every attempt waits for its turn (see ``waitForTurn(in:)``). A wait the server asks for
    /// (``asksForPause(status:retryAfter:)``) holds back the other tiles too. The server is
    /// not asked for any more tiles if that wait is longer than ``maxRetryWait``, or if it was
    /// this tile's last attempt and the server delivered no other tile since its first: the
    /// pause then keeps coming back.
    ///
    /// A request that waited in vain for a connection (see
    /// ``waitedForConnection(took:resourceTimeout:)``) is the tile's last, so an outage is
    /// reported after one such wait and not after four.
    ///
    /// - Parameters:
    ///   - url: The tile's URL.
    ///   - download: The download the tile belongs to.
    /// - Returns: The tile, or why it was given up.
    /// - Throws: `CancellationError` if the download was cancelled.
    private func fetchTile(from url: URL, for download: RegionDownload) async throws -> TileOutcome {
        let deliveredBefore = download.deliveredTiles
        let resourceTimeout = Duration.seconds(session.configuration.timeoutIntervalForResource)
        var attempt = 0
        var serverAnswered = false
        while true {
            try await waitForTurn(in: download)
            if let reason = download.finalReason { return .refused(reason: reason) }

            var status: Int?
            var serverWait: TimeInterval?
            var waitedForConnection = false
            let outcome: TileOutcome
            let failure: String
            let started = ContinuousClock.now
            do {
                let (data, response) = try await session.data(from: url)
                serverAnswered = true
                let httpResponse = response as? HTTPURLResponse
                status = httpResponse?.statusCode
                let contentType = httpResponse?.value(forHTTPHeaderField: "Content-Type")
                if let status, Self.httpSuccess.contains(status),
                   Self.isTileImage(data, contentType: contentType) {
                    download.deliveredTiles += 1
                    return .tile(data, fromCache: false)
                }
                serverWait = httpResponse.flatMap { Self.retryAfter(in: $0, now: Date()) }
                outcome = .refused(reason: Self.failureReason(status: status, retryAfter: serverWait))
                failure = "HTTP \(status ?? 0), \(data.count) bytes of \(contentType ?? "no content type")"
                    + (serverWait.map { ", server asks for a wait of \($0) s" } ?? "")
            } catch {
                // URLSession reports a cancelled task as a URLError
                try Task.checkCancellation()
                waitedForConnection = Self.waitedForConnection(
                    took: started.duration(to: .now), resourceTimeout: resourceTimeout
                )
                // An earlier answer shows that the server can be reached
                outcome = serverAnswered
                    ? .refused(reason: Self.failureReason(status: nil, retryAfter: nil))
                    : .noAnswer(error, waitedForConnection: waitedForConnection)
                failure = error.localizedDescription
            }

            let wait = waitedForConnection
                ? nil : Self.tileRetryDelay(attempt: attempt, status: status, retryAfter: serverWait)
            let asksForPause = Self.asksForPause(status: status, retryAfter: serverWait)
            if asksForPause {
                let pauseLength = wait ?? serverWait ?? 0
                if pauseLength > Self.maxRetryWait
                    || (wait == nil && download.deliveredTiles == deliveredBefore) {
                    download.finalReason = Self.failureReason(status: status, retryAfter: serverWait)
                } else {
                    pause(download, for: pauseLength)
                }
            }
            guard let wait else {
                print("Tile \(url) given up after \(attempt + 1) attempt(s): \(failure)")
                return outcome
            }
            print("Tile \(url): \(failure); trying again in \(wait) s")
            if !asksForPause { try await sleep(wait) }
            attempt += 1
        }
    }

    /// Estimates the download size in bytes for a region request.
    ///
    /// Uses the ``RegionSelectionRequest/estimatedSizeBytes`` calculation based on
    /// an average tile size assumption.
    ///
    /// - Parameter request: The ``RegionSelectionRequest`` to estimate.
    /// - Returns: The estimated download size in bytes.
    func estimateDownloadSize(for request: RegionSelectionRequest) -> Int64 {
        request.estimatedSizeBytes
    }
}

// MARK: - Array Extension for Chunking

extension Array {
    /// Splits an array into sub-arrays of the specified size.
    ///
    /// The last chunk may contain fewer elements if the array length is not
    /// evenly divisible by the chunk size.
    ///
    /// - Parameter size: The maximum number of elements in each chunk.
    /// - Returns: An array of sub-arrays, each containing at most `size` elements.
    func chunked(into size: Int) -> [[Element]] {
        stride(from: 0, to: count, by: size).map {
            Array(self[$0..<Swift.min($0 + size, count)])
        }
    }
}
