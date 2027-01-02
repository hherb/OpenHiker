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

import XCTest
@testable import OpenHiker

/// Tests the retry policy of a region download (#135): which failures are tried again
/// (``TileDownloader/tileRetryDelay(attempt:status:retryAfter:)``), how `Retry-After` is read
/// (``TileDownloader/retryAfter(in:now:)``), and what a whole download does with tiles that
/// fail. The policy is Android's (#122, `TileRetryTest.kt`).
///
/// The downloads run through the app's own session configuration with ``StubTileServer``
/// in place of the network. The waits between attempts are recorded, not waited out.
final class TileDownloaderTests: XCTestCase {

    /// Stands in for the Documents and the cache directory; removed in `tearDownWithError`.
    private var tempDir: URL!

    /// The waits the downloader asked for, in seconds.
    private let waits = Recorder<TimeInterval>()

    /// The downloader's clock. It moves only when the downloader waits.
    private let clock = TestClock()

    /// What the downloads that ended by a throw told about their server.
    private let leftAlone = Recorder<(pause: TimeInterval, endedRequests: Bool)>()

    /// Path of the only tile of zoom level 0.
    private let worldTile = "/0/0/0.png"

    /// Paths of the four tiles of zoom level 1.
    private let zoomOneTiles = ["/1/0/0.png", "/1/0/1.png", "/1/1/0.png", "/1/1/1.png"]

    /// Gives each test its own empty folder and a server without queued answers.
    override func setUpWithError() throws {
        tempDir = FileManager.default.temporaryDirectory
            .appendingPathComponent("TileDownloaderTests-\(UUID().uuidString)", isDirectory: true)
        try FileManager.default.createDirectory(at: tempDir, withIntermediateDirectories: true)
        StubTileServer.reset()
    }

    /// Removes the test's folder.
    override func tearDownWithError() throws {
        try? FileManager.default.removeItem(at: tempDir)
    }

    /// A downloader that asks ``StubTileServer`` and keeps its files in `tempDir`.
    ///
    /// - Parameters:
    ///   - resourceTimeout: Longest time one request may take, or `nil` for the app's own.
    ///   - minRequestInterval: Minimum interval between requests; the app's own by default.
    ///   - beforeWait: Runs before each wait, which itself takes no time.
    private func makeDownloader(
        resourceTimeout: TimeInterval? = nil,
        minRequestInterval: Duration = .milliseconds(50),
        beforeWait: @escaping @Sendable () async throws -> Void = {}
    ) -> TileDownloader {
        let configuration = TileDownloader.makeSessionConfiguration()
        configuration.protocolClasses = [StubTileServer.self]
        if let resourceTimeout { configuration.timeoutIntervalForResource = resourceTimeout }
        return TileDownloader(
            configuration: configuration,
            documentsDirectory: tempDir,
            cachesDirectory: tempDir,
            minRequestInterval: minRequestInterval,
            sleep: { [waits, clock] in
                try await beforeWait()
                waits.append($0)
                clock.advance(by: $0)
            },
            now: { [clock] in clock.now },
            leaveServerAlone: { [leftAlone] in leftAlone.append(($0, $1)) }
        )
    }

    /// Asks for every tile of the world at `zoomLevels`: 1 tile at zoom 0, 4 at zoom 1.
    private func request(_ zoomLevels: ClosedRange<Int>) -> RegionSelectionRequest {
        RegionSelectionRequest(
            name: "World",
            boundingBox: BoundingBox(north: 80, south: -80, east: 179, west: -179),
            zoomLevels: zoomLevels
        )
    }

    /// Downloads the world tile after the server gave `answers`; the tile itself comes last.
    private func downloadWorldTile(after answers: StubTileServer.Answer...) async throws -> RegionTileDownload {
        StubTileServer.queue(answers, for: worldTile)
        return try await makeDownloader().downloadRegion(request(0...0)) { _ in }
    }

    /// The names of the files left in the regions folder.
    private func regionFiles() throws -> [String] {
        try FileManager.default.contentsOfDirectory(
            atPath: tempDir.appendingPathComponent("regions").path
        )
    }

    /// Runs `operation` and returns the error it throws; fails the test if it throws none.
    private func errorThrown(
        by operation: () async throws -> RegionTileDownload,
        line: UInt = #line
    ) async -> Error? {
        do {
            _ = try await operation()
            XCTFail("expected an error", line: line)
            return nil
        } catch {
            return error
        }
    }

    // MARK: - tileRetryDelay

    /// The waits before the second, third and fourth attempt are 2 s, 4 s and 8 s.
    func testTheWaitDoublesWithEachAttempt() {
        let delays = (0...2).map { TileDownloader.tileRetryDelay(attempt: $0, status: 503, retryAfter: nil) }
        XCTAssertEqual(delays, [2, 4, 8])
    }

    /// A tile gets four attempts, so the fourth failure asks for no further wait.
    func testTheFourthFailureIsTheLast() {
        XCTAssertNil(TileDownloader.tileRetryDelay(attempt: 3, status: 503, retryAfter: nil))
    }

    /// No answer, an empty 2xx answer, 408, 429 and 5xx may turn out differently next time.
    func testFailuresThatMayChangeAreTriedAgain() {
        for status in [nil, 200, 204, 408, 429, 500, 502, 503, 504] {
            XCTAssertEqual(
                TileDownloader.tileRetryDelay(attempt: 0, status: status, retryAfter: nil), 2,
                "status \(String(describing: status))"
            )
        }
    }

    /// Any other status is final, even if the server names a wait.
    func testAnswersThatWillNotChangeAreNotAskedForAgain() {
        for status in [301, 304, 400, 401, 403, 404, 410, 418] {
            XCTAssertNil(
                TileDownloader.tileRetryDelay(attempt: 0, status: status, retryAfter: 1), "status \(status)"
            )
        }
    }

    /// The server's `Retry-After` counts only if it is longer than the app's own wait.
    func testOnlyALongerServerWaitReplacesTheBackoff() {
        XCTAssertEqual(TileDownloader.tileRetryDelay(attempt: 0, status: 429, retryAfter: 5), 5)
        XCTAssertEqual(TileDownloader.tileRetryDelay(attempt: 0, status: 503, retryAfter: 60), 60)
        XCTAssertEqual(TileDownloader.tileRetryDelay(attempt: 1, status: 429, retryAfter: 1), 4)
    }

    /// A wait of more than a minute would hold up the tile's whole batch.
    func testAServerWaitOfMoreThanAMinuteGivesTheTileUp() {
        XCTAssertNil(TileDownloader.tileRetryDelay(attempt: 0, status: 429, retryAfter: 61))
    }

    // MARK: - isTileImage

    /// An answer is a tile if the server calls it an image or if it starts like a PNG file
    /// (#142). The second rule covers a server that sends no `Content-Type`.
    func testOnlyAnImageIsATile() {
        let png = Data([0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 1, 2])
        let page = Data("<html>error</html>".utf8)

        XCTAssertTrue(TileDownloader.isTileImage(Data([1, 2, 3]), contentType: "image/jpeg"))
        XCTAssertTrue(TileDownloader.isTileImage(Data([1, 2, 3]), contentType: "IMAGE/PNG"))
        XCTAssertTrue(TileDownloader.isTileImage(png, contentType: nil))
        XCTAssertTrue(TileDownloader.isTileImage(png, contentType: "application/octet-stream"))

        XCTAssertFalse(TileDownloader.isTileImage(page, contentType: "text/html; charset=utf-8"))
        XCTAssertFalse(TileDownloader.isTileImage(page, contentType: "application/json"))
        XCTAssertFalse(TileDownloader.isTileImage(page, contentType: nil))
        XCTAssertFalse(TileDownloader.isTileImage(png.prefix(4), contentType: nil))
        XCTAssertFalse(TileDownloader.isTileImage(Data(), contentType: "image/png"))
    }

    // MARK: - retryAfter

    /// Reads a `Retry-After` header, 30 s after the epoch.
    private func readRetryAfter(_ value: String?) throws -> TimeInterval? {
        let response = try XCTUnwrap(HTTPURLResponse(
            url: URL(fileURLWithPath: "/"), statusCode: 429, httpVersion: nil,
            headerFields: value.map { ["Retry-After": $0] }
        ))
        return TileDownloader.retryAfter(in: response, now: Date(timeIntervalSince1970: 30))
    }

    /// `Retry-After` holds either a number of seconds or an HTTP date.
    func testRetryAfterIsReadAsSecondsOrAsADate() throws {
        XCTAssertEqual(try readRetryAfter("120"), 120)
        XCTAssertEqual(try readRetryAfter("Thu, 01 Jan 1970 00:01:30 GMT"), 60)
    }

    /// A negative number or a date in the past means the retry may start at once.
    func testARetryAfterInThePastIsNoWait() throws {
        XCTAssertEqual(try readRetryAfter("-5"), 0)
        XCTAssertEqual(try readRetryAfter("Thu, 01 Jan 1970 00:00:10 GMT"), 0)
    }

    /// Without a readable header the app's own wait applies.
    func testAMissingOrUnreadableRetryAfterIsNil() throws {
        XCTAssertNil(try readRetryAfter(nil))
        XCTAssertNil(try readRetryAfter("soon"))
        XCTAssertNil(try readRetryAfter("nan"))
    }

    // MARK: - downloadRegion: retries

    /// A 5xx answer is tried again, and the tile that follows is stored.
    func testServerErrorsAreRetriedWithADoublingWait() async throws {
        let download = try await downloadWorldTile(after: .status(503), .status(500))
        XCTAssertEqual(download.storedTiles, 1)
        XCTAssertEqual(waits.values, [2, 4])
    }

    /// A request without an answer is tried again.
    func testANetworkErrorIsRetried() async throws {
        let download = try await downloadWorldTile(after: .error(.networkConnectionLost))
        XCTAssertEqual(download.storedTiles, 1)
        XCTAssertEqual(waits.values, [2])
    }

    /// A 200 answer without a body is not a tile and is tried again.
    func testAnEmptyTileIsRetried() async throws {
        let download = try await downloadWorldTile(after: .status(200))
        XCTAssertEqual(download.storedTiles, 1)
        XCTAssertEqual(waits.values, [2])
    }

    /// The server's wait applies to the attempt it answered, not to later ones.
    func testTheServersRetryAfterIsWaitedOutForOneAttempt() async throws {
        _ = try await downloadWorldTile(after: .status(429, retryAfter: "5"), .status(500))
        XCTAssertEqual(waits.values, [5, 4])
    }

    /// `URLSession`'s own cache could answer the retry of an empty tile with the empty tile.
    func testTheSessionKeepsNoHTTPCache() {
        XCTAssertNil(TileDownloader.makeSessionConfiguration().urlCache)
    }

    // MARK: - downloadRegion: the pause all tiles share (#137)

    /// While one tile waits as the server asked, the other tiles of the region wait too.
    func testAPauseHoldsBackTheOtherTiles() async throws {
        for path in zoomOneTiles { StubTileServer.queue([.status(429, retryAfter: "5")], for: path) }
        let askedDuringWait = Recorder<Int>()
        let downloader = makeDownloader(beforeWait: {
            let askedBefore = StubTileServer.requests.count
            // Long enough for all four tiles to be asked for, 50 ms apart, if nothing held them back
            try await Task.sleep(for: .milliseconds(400))
            askedDuringWait.append(StubTileServer.requests.count - askedBefore)
        })

        let download = try await downloader.downloadRegion(request(1...1)) { _ in }

        XCTAssertEqual(download.storedTiles, 4)
        // One request may have been on its way when the pause began
        XCTAssertLessThanOrEqual(try XCTUnwrap(askedDuringWait.values.first), 1)
    }

    /// The user sees why the download does not move, and that it goes on.
    func testAPauseIsShownInTheProgress() async throws {
        StubTileServer.queue([.status(429, retryAfter: "5")], for: worldTile)
        let progress = Recorder<RegionDownloadProgress>()
        _ = try await makeDownloader().downloadRegion(request(0...0)) { progress.append($0) }
        XCTAssertEqual(progress.values.map(\.status.description), [
            "Downloading tiles...", "The map server asked for a pause. Waiting...",
            "Downloading tiles...", "Complete"
        ])
    }

    /// A 5xx answer that names no wait concerns only its own tile.
    func testAServerErrorWithoutRetryAfterIsNoPause() async throws {
        StubTileServer.queue([.status(503)], for: worldTile)
        let progress = Recorder<RegionDownloadProgress>()
        _ = try await makeDownloader().downloadRegion(request(0...0)) { progress.append($0) }
        XCTAssertEqual(progress.values.count, 3)
    }

    /// A server that asks for an hour is left alone. The tiles so far are kept.
    func testALongPauseEndsTheRequestsAndKeepsTheTiles() async throws {
        for path in zoomOneTiles { StubTileServer.queue([.status(429, retryAfter: "3600")], for: path) }
        // Zoom 3 makes it more than the 36 tiles after which a server counts as failing
        let download = try await makeDownloader().downloadRegion(request(0...3)) { _ in }

        XCTAssertEqual(download.storedTiles, 1)
        XCTAssertEqual(StubTileServer.requests.filter { $0.hasPrefix("/2/") || $0.hasPrefix("/3/") }, [])
        XCTAssertEqual(waits.values, [])
        XCTAssertEqual(
            download.missingTilesNote,
            "84 of 85 map tiles could not be downloaded. The map server asked for a pause. "
                + "OpenHiker keeps trying to get them while it is open."
        )
        XCTAssertEqual(download.pendingTiles, 84)
        XCTAssertEqual(download.serverWait, 3600)
        XCTAssertFalse(download.serverFailed)
    }

    /// A tile told to wait four times, with no other tile in between, shows that waiting does
    /// not help.
    func testAPauseThatKeepsComingBackEndsTheRequests() async throws {
        for path in zoomOneTiles {
            StubTileServer.queue(Array(repeating: .status(429, retryAfter: "60"), count: 4), for: path)
        }
        let download = try await makeDownloader().downloadRegion(request(0...2)) { _ in }

        XCTAssertEqual(download.storedTiles, 1)
        XCTAssertEqual(StubTileServer.requests.filter { $0.hasPrefix("/2/") }, [])
    }

    /// A pause that one tile met on its last attempt does not end the requests if the server
    /// delivers other tiles, but the result tells that it still lasts.
    func testAPauseThatStillLastsAtTheEndIsInTheResult() async throws {
        StubTileServer.queue(Array(repeating: .status(429, retryAfter: "50"), count: 4), for: zoomOneTiles[0])
        let download = try await makeDownloader().downloadRegion(request(1...1)) { _ in }

        XCTAssertEqual(download.storedTiles, 3)
        XCTAssertEqual(download.serverWait, 0)
        XCTAssertEqual(download.pauseLeft, 50)
    }

    /// An area that is too large, or lies across 180° longitude, fails before any tile is asked
    /// for and leaves no file behind (#157).
    func testAnAreaThatCannotBeDownloadedIsRefused() async throws {
        let acrossTheLine = RegionSelectionRequest(
            name: "Fiji", boundingBox: BoundingBox(north: -16, south: -17, east: 181, west: 179), zoomLevels: 1...2
        )
        for (area, reason) in [(request(0...9), "too large"), (acrossTheLine, "180°")] {
            let downloader = makeDownloader(minRequestInterval: .milliseconds(1))
            let error = await errorThrown { try await downloader.downloadRegion(area) { _ in } }
            XCTAssertTrue(error?.localizedDescription.contains(reason) == true, "\(String(describing: error))")
        }
        XCTAssertEqual(StubTileServer.requests, [])
        XCTAssertFalse(FileManager.default.fileExists(atPath: tempDir.appendingPathComponent("regions").path))
    }

    /// The limit counts the tiles of all zoom levels. Android tests the same area.
    func testAnAreaUpToTheLimitCanBeDownloaded() {
        // 101,722 tiles at zoom levels 12 to 16, of which 76,032 at level 16
        let area = BoundingBox(north: 47.9, south: 46.8, east: 12.1, west: 10.7)
        XCTAssertNil(area.downloadProblem(zoomLevels: 16...16))
        XCTAssertTrue(area.downloadProblem(zoomLevels: 12...16)?.contains("too large") == true)
        let innsbruck = BoundingBox(north: 47.3, south: 47.2, east: 11.45, west: 11.35)
        XCTAssertNil(innsbruck.downloadProblem(zoomLevels: 12...16))
    }

    /// An area from a map counts its longitudes on past 180°; one around a point (a request from
    /// the watch) has them wrapped. An area that ends at exactly 180° is refused too.
    func testAnAreaAcrossTheDateLineIsRecognised() {
        for (west, east) in [(179.0, -179.0), (179, 181), (-181, -179), (179, 180)] {
            let area = BoundingBox(north: -16, south: -17, east: east, west: west)
            XCTAssertTrue(area.downloadProblem(zoomLevels: 12...16)?.contains("180°") == true, "\(west) to \(east)")
        }
    }

    /// A server that asks for fewer requests without naming a time is left alone for a while,
    /// also after a download that failed because of it.
    func testAPauseWithoutATimeStillLeavesTheServerAlone() async throws {
        StubTileServer.queue(Array(repeating: .status(429), count: 4), for: worldTile)
        let error = await errorThrown { try await makeDownloader().downloadRegion(request(0...0)) { _ in } }
        XCTAssertTrue(error is TileDownloadError, "\(String(describing: error))")
        XCTAssertEqual(leftAlone.values.map(\.pause), [60])
        XCTAssertEqual(leftAlone.values.map(\.endedRequests), [true])
    }

    /// A download that is cancelled while it waits for the server still tells how long the
    /// pause lasts (#165). The server did not end the requests.
    func testACancelledDownloadTellsThePauseThatIsLeft() async throws {
        StubTileServer.queue([.status(429, retryAfter: "30")], for: worldTile)
        let downloader = makeDownloader(beforeWait: { [clock] in
            clock.advance(by: 10)
            throw CancellationError()
        })
        let error = await errorThrown { try await downloader.downloadRegion(request(0...0)) { _ in } }
        XCTAssertTrue(error is CancellationError, "\(String(describing: error))")
        XCTAssertEqual(leftAlone.values.map(\.pause), [20])
        XCTAssertEqual(leftAlone.values.map(\.endedRequests), [false])
    }

    /// Only the tiles the server did not refuse for good are tried again.
    func testTheNoteTellsHowManyTilesAreTriedAgain() async throws {
        for path in zoomOneTiles.prefix(2) { StubTileServer.queue([.status(404)], for: path) }
        StubTileServer.queue(Array(repeating: .status(503), count: 4), for: zoomOneTiles[2])
        let download = try await makeDownloader().downloadRegion(request(1...1)) { _ in }
        XCTAssertEqual(
            download.missingTilesNote,
            "3 of 4 map tiles could not be downloaded. The map server does not provide them (HTTP 404). "
                + "OpenHiker keeps trying to get 1 of them while it is open."
        )
    }

    /// A busy server that delivers tiles between its pauses is worth waiting for.
    func testATileGivenUpWhileOthersArriveDoesNotEndTheRequests() async throws {
        StubTileServer.queue(Array(repeating: .status(429), count: 4), for: zoomOneTiles[0])
        let download = try await makeDownloader().downloadRegion(request(1...2)) { _ in }
        XCTAssertEqual(download.storedTiles, 19)
    }

    // MARK: - downloadRegion: a server that only fails (#145)

    /// Paths of all tiles of the world at `zoom`, in the order a download asks for them.
    private func paths(zoom: Int) -> [String] {
        request(zoom...zoom).boundingBox.tileRanges(zoomLevels: zoom...zoom)
            .flatMap { $0.allTiles() }
            .map { "/\($0.z)/\($0.x)/\($0.y).png" }
    }

    /// Makes the server fail all four attempts for each tile at `paths`, without naming a wait.
    private func breakTheServer(for paths: some Sequence<String>) {
        for path in paths { StubTileServer.queue(Array(repeating: .status(503), count: 4), for: path) }
    }

    /// Each tile has its own four attempts, so without a limit a server that only fails would
    /// keep a large region busy for many minutes. The tiles so far are kept.
    func testAServerThatFailsTileAfterTileIsNotAskedForTheRest() async throws {
        breakTheServer(for: paths(zoom: 3))
        let download = try await makeDownloader(minRequestInterval: .milliseconds(1))
            .downloadRegion(request(0...4)) { _ in }

        XCTAssertEqual(StubTileServer.requests.filter { $0.hasPrefix("/4/") }, [])
        XCTAssertEqual(download.storedTiles, [0, 1, 2].map { paths(zoom: $0).count }.reduce(0, +))
        XCTAssertEqual(download.pendingTiles, download.totalTiles - download.storedTiles)
        XCTAssertEqual(download.failure, TileDownloader.failure(status: 503, retryAfter: nil))
        XCTAssertEqual(download.serverWait, 0)
        XCTAssertTrue(download.serverFailed)
    }

    /// A download without any tile tells too that the server only failed (#153).
    func testADownloadWithoutATileTellsThatTheServerFailed() async throws {
        breakTheServer(for: paths(zoom: 3))
        let error = await errorThrown {
            try await makeDownloader(minRequestInterval: .milliseconds(1)).downloadRegion(request(3...3)) { _ in }
        }
        XCTAssertTrue(error is TileDownloadError, "\(String(describing: error))")
        XCTAssertEqual(leftAlone.values.map(\.pause), [0])
        XCTAssertEqual(leftAlone.values.map(\.endedRequests), [true])
    }

    /// A tile that arrives shows that the server works, however many it fails for. Those it
    /// fails for are given up last, because all tiles of a batch are asked for at once.
    func testAServerThatDeliversTilesInBetweenIsAskedForAll() async throws {
        let broken = paths(zoom: 3).dropFirst()
        breakTheServer(for: broken)
        let download = try await makeDownloader(minRequestInterval: .milliseconds(1))
            .downloadRegion(request(3...4)) { _ in }
        XCTAssertEqual(download.storedTiles, download.totalTiles - broken.count)
        XCTAssertFalse(download.serverFailed)
    }

    /// Exactly 36 tiles given up end the requests. Refused and cached tiles in between change
    /// nothing.
    func testOnlyADeliveredTileShowsThatTheServerWorks() async throws {
        let downloader = makeDownloader(minRequestInterval: .milliseconds(1))
        let refused = paths(zoom: 3).prefix(32)
        for path in refused { StubTileServer.queue([.status(404)], for: path) }
        _ = try await downloader.downloadRegion(request(3...3)) { _ in } // Caches the other 32
        StubTileServer.reset()

        let zoomFour = paths(zoom: 4)
        for path in refused + zoomFour[20..<150] { StubTileServer.queue([.status(404)], for: path) }
        breakTheServer(for: paths(zoom: 2) + zoomFour.prefix(20)) // 16 + 20 tiles
        let download = try await downloader.downloadRegion(request(1...4)) { _ in }

        // The second batch of zoom 4
        XCTAssertTrue(Set(zoomFour.dropFirst(150)).isDisjoint(with: StubTileServer.requests))
        XCTAssertEqual(download.failure, TileDownloader.failure(status: 503, retryAfter: nil))
    }

    /// A refused tile costs one request and says nothing about the others.
    func testTilesTheServerRefusesForGoodDoNotEndTheRequests() async throws {
        for path in paths(zoom: 3) { StubTileServer.queue([.status(404)], for: path) }
        let download = try await makeDownloader(minRequestInterval: .milliseconds(1))
            .downloadRegion(request(3...4)) { _ in }
        XCTAssertEqual(download.storedTiles, paths(zoom: 4).count)
    }

    /// Tiles from the cache need no request, so a server that wants none does not matter.
    func testCachedTilesAreStoredAfterTheServerAskedForALongPause() async throws {
        let downloader = makeDownloader()
        _ = try await downloader.downloadRegion(request(1...1)) { _ in }
        StubTileServer.queue([.status(429, retryAfter: "3600")], for: worldTile)

        let download = try await downloader.downloadRegion(request(0...1)) { _ in }
        XCTAssertEqual(download.storedTiles, 4)
    }

    /// The next download asks the server again.
    func testALongPauseDoesNotOutliveItsDownload() async throws {
        let downloader = makeDownloader()
        StubTileServer.queue([.status(429, retryAfter: "3600")], for: worldTile)
        _ = await errorThrown { try await downloader.downloadRegion(request(0...0)) { _ in } }
        let again = try await downloader.downloadRegion(request(0...0)) { _ in }
        XCTAssertEqual(again.storedTiles, 1)
    }

    /// Each kind of failure tells the user what went wrong and what to do.
    func testTheFailureSaysWhatToDo() {
        let pause = "The map server asked for a pause."
        XCTAssertEqual(TileDownloader.failure(status: 429, retryAfter: 1).text, "\(pause) Try again in about 1 min.")
        XCTAssertEqual(TileDownloader.failure(status: 503, retryAfter: 61).text, "\(pause) Try again in about 2 min.")
        XCTAssertEqual(TileDownloader.failure(status: 429, retryAfter: nil).text, "\(pause) Try again later.")
        XCTAssertEqual(TileDownloader.failure(status: 429, retryAfter: 0).text, "\(pause) Try again later.")
        XCTAssertEqual(
            TileDownloader.failure(status: 429, retryAfter: TimeInterval(Int.max)).text, "\(pause) Try again later."
        )
        XCTAssertEqual(
            TileDownloader.failure(status: nil, retryAfter: nil).text,
            "The map server could not be reached. Check the internet connection and try again."
        )
        XCTAssertEqual(
            TileDownloader.failure(status: 503, retryAfter: nil).text,
            "The map server has a problem (HTTP 503). Try again later."
        )
        XCTAssertEqual(
            TileDownloader.failure(status: 200, retryAfter: nil).text,
            "The map server did not send a map image. Try again later."
        )
        XCTAssertEqual(
            TileDownloader.failure(status: 404, retryAfter: 1).text,
            "The map server does not provide them (HTTP 404). Choose a lower maximum zoom or another map source."
        )
    }

    // MARK: - downloadRegion: missing tiles

    /// Tiles the server refuses for good are asked for once, left out and reported.
    func testARefusedTileIsAskedForOnceAndCounted() async throws {
        StubTileServer.queue([.status(404)], for: zoomOneTiles[0])
        StubTileServer.queue([.status(403)], for: zoomOneTiles[1])
        StubTileServer.queue([.status(404)], for: zoomOneTiles[2])

        let progress = Recorder<RegionDownloadProgress>()
        let download = try await makeDownloader().downloadRegion(request(0...1)) { progress.append($0) }

        XCTAssertEqual(StubTileServer.requests.count, 5)
        XCTAssertEqual(waits.values, [])
        XCTAssertEqual(download.totalTiles, 5)
        XCTAssertEqual(download.storedTiles, 2)
        XCTAssertEqual(download.pendingTiles, 0)
        XCTAssertEqual(region(download, 0...1).pendingTiles, 0)
        XCTAssertEqual(
            download.missingTilesNote,
            "3 of 5 map tiles could not be downloaded. The map server does not provide them (HTTP 404). "
                + "Choose a lower maximum zoom or another map source."
        )
        XCTAssertEqual(progress.values.last?.downloadedTiles, 2)
        XCTAssertEqual(progress.values.last?.isComplete, true)
    }

    /// After four failed attempts the tile is left out; the rest of the region is stored.
    func testATileThatFailsFourTimesIsGivenUp() async throws {
        StubTileServer.queue(Array(repeating: .status(500), count: 4), for: zoomOneTiles[0])
        let download = try await makeDownloader().downloadRegion(request(1...1)) { _ in }
        XCTAssertEqual(download.storedTiles, 3)
        XCTAssertEqual(waits.values, [2, 4, 8])
    }

    /// A complete download reports nothing missing, and its file holds the tiles and the name.
    func testACompleteRegionHasNoNoteAndHoldsTheTiles() async throws {
        let download = try await makeDownloader().downloadRegion(request(0...1)) { _ in }

        XCTAssertNil(download.missingTilesNote)
        let store = TileStore(path: download.fileURL.path)
        try store.open()
        defer { store.close() }
        XCTAssertEqual(try store.getTile(TileCoordinate(x: 1, y: 0, z: 1)), StubTileServer.tile)
        XCTAssertEqual(store.metadata?.name, "World")
    }

    /// A region without a single tile is an error, not an empty map.
    func testADownloadWithoutAnyTileFailsAndLeavesNoFile() async throws {
        StubTileServer.queue([.status(404)], for: worldTile)
        let error = await errorThrown { try await makeDownloader().downloadRegion(request(0...0)) { _ in } }
        XCTAssertEqual(
            error?.localizedDescription,
            "None of the 1 map tiles could be downloaded. The map server does not provide them (HTTP 404). "
                + "Choose a lower maximum zoom or another map source."
        )
        XCTAssertEqual(try regionFiles(), [])
    }

    // MARK: - downloadRegion: tile cache

    /// A second download of the same region takes every tile from the cache.
    func testCachedTilesAreNotAskedForAgain() async throws {
        let downloader = makeDownloader()
        _ = try await downloader.downloadRegion(request(0...1)) { _ in }
        let again = try await downloader.downloadRegion(request(0...1)) { _ in }
        XCTAssertEqual(again.storedTiles, 5)
        XCTAssertEqual(StubTileServer.requests.count, 5)
    }

    /// Older versions of the app cached an empty answer as if it were the tile.
    func testAnEmptyCachedTileIsFetched() async throws {
        let folder = tempDir.appendingPathComponent("TileCache/OpenTopoMap/0/0", isDirectory: true)
        try FileManager.default.createDirectory(at: folder, withIntermediateDirectories: true)
        try Data().write(to: folder.appendingPathComponent("0.png"))
        _ = try await downloadWorldTile()
        XCTAssertEqual(StubTileServer.requests, [worldTile])
    }

    // MARK: - downloadRegion: network outage and cancel

    /// One tile without an answer is left out while the server answers for the others.
    func testATileWithoutAnAnswerDoesNotEndTheDownload() async throws {
        StubTileServer.queue(Array(repeating: .error(.timedOut), count: 4), for: zoomOneTiles[0])
        let download = try await makeDownloader().downloadRegion(request(1...1)) { _ in }
        XCTAssertEqual(download.storedTiles, 3)
    }

    /// Makes the requests for the tiles at `paths` fail without an answer, four times each.
    private func cutTheNetwork(for paths: some Sequence<String>) {
        for path in paths {
            StubTileServer.queue(Array(repeating: .error(.notConnectedToInternet), count: 4), for: path)
        }
    }

    /// A batch in which no tile gets an answer ends the requests. Without a single tile the
    /// download fails with the network's error.
    func testAnOutageBeforeTheFirstTileFailsAndLeavesNoFile() async throws {
        cutTheNetwork(for: zoomOneTiles)
        let error = await errorThrown { try await makeDownloader().downloadRegion(request(1...2)) { _ in } }
        XCTAssertEqual((error as? URLError)?.code, .notConnectedToInternet)
        XCTAssertEqual(StubTileServer.requests.filter { $0.hasPrefix("/2/") }, [])
        XCTAssertEqual(try regionFiles(), [])
        XCTAssertTrue(leftAlone.values.isEmpty, "the server did nothing wrong")
    }

    /// An incomplete map is better than none, so an outage keeps the tiles that arrived.
    func testAnOutageKeepsTheTilesThatArrived() async throws {
        cutTheNetwork(for: zoomOneTiles)
        let download = try await makeDownloader().downloadRegion(request(0...2)) { _ in }

        XCTAssertEqual(download.storedTiles, 1)
        XCTAssertEqual(download.pendingTiles, 20)
        XCTAssertEqual(StubTileServer.requests.filter { $0.hasPrefix("/2/") }, [])
        XCTAssertEqual(
            download.missingTilesNote,
            "20 of 21 map tiles could not be downloaded. The map server could not be reached. "
                + "OpenHiker keeps trying to get them while it is open."
        )
    }

    /// However many tiles get no answer, that is no failing server (#153): with the network
    /// back, opening the app may ask for them at once.
    func testALostNetworkIsNotAFailingServer() async throws {
        cutTheNetwork(for: paths(zoom: 3))
        let download = try await makeDownloader(minRequestInterval: .milliseconds(1))
            .downloadRegion(request(0...3)) { _ in }
        XCTAssertEqual(download.pendingTiles, paths(zoom: 3).count)
        XCTAssertEqual(download.failure, TileDownloader.failure(status: nil, retryAfter: nil))
        XCTAssertFalse(download.serverFailed)
    }

    /// Tiles from the cache say nothing about the network.
    func testAnOutageIsSeenWhenTheOtherTilesAreCached() async throws {
        let downloader = makeDownloader()
        for path in zoomOneTiles.prefix(2) { StubTileServer.queue([.status(404)], for: path) }
        _ = try await downloader.downloadRegion(request(1...1)) { _ in }

        cutTheNetwork(for: zoomOneTiles.prefix(2))
        let download = try await downloader.downloadRegion(request(1...2)) { _ in }
        XCTAssertEqual(download.storedTiles, 2)
        XCTAssertEqual(StubTileServer.requests.filter { $0.hasPrefix("/2/") }, [])
    }

    /// One tile that never gets an answer may be that tile's trouble. A second download, made
    /// to fill the gap, must not fail because the other tiles now come from the cache.
    func testOneTileWithoutAnAnswerIsNotAnOutage() async throws {
        let downloader = makeDownloader()
        StubTileServer.queue(Array(repeating: .error(.timedOut), count: 8), for: zoomOneTiles[0])
        _ = try await downloader.downloadRegion(request(1...1)) { _ in }

        let again = try await downloader.downloadRegion(request(1...1)) { _ in }
        XCTAssertEqual(again.storedTiles, 3)
    }

    /// A server that refuses tiles can be reached, so the tiles without an answer are no outage.
    func testARefusedTileShowsThatTheServerAnswers() async throws {
        for path in zoomOneTiles.prefix(2) { StubTileServer.queue([.status(404)], for: path) }
        for path in zoomOneTiles.suffix(2) {
            StubTileServer.queue(Array(repeating: .error(.timedOut), count: 4), for: path)
        }
        let download = try await makeDownloader().downloadRegion(request(0...1)) { _ in }
        XCTAssertEqual(download.storedTiles, 1)
    }

    /// The server answered the tile's first request, so the network is not gone, although
    /// the tile's last request and every other tile of the batch got no answer.
    func testAnAnswerBeforeTheLastAttemptStillShowsThatTheServerAnswers() async throws {
        StubTileServer.queue(
            [.status(503)] + Array(repeating: .error(.timedOut), count: 3), for: zoomOneTiles[0]
        )
        for path in zoomOneTiles.dropFirst() {
            StubTileServer.queue(Array(repeating: .error(.timedOut), count: 4), for: path)
        }
        let download = try await makeDownloader().downloadRegion(request(0...1)) { _ in }
        XCTAssertEqual(download.storedTiles, 1)
    }

    /// Real servers send a page with their errors. It is not a tile: it is neither stored nor
    /// cached, and a 5xx with a page is tried again like one without.
    func testAnErrorAnswerWithABodyIsNotATile() async throws {
        let page = Data("<html>error</html>".utf8)
        StubTileServer.queue([.status(404, body: page)], for: zoomOneTiles[0])
        StubTileServer.queue([.status(503, body: page)], for: zoomOneTiles[1])
        let downloader = makeDownloader()

        let download = try await downloader.downloadRegion(request(1...1)) { _ in }
        XCTAssertEqual(download.storedTiles, 3)
        XCTAssertEqual(waits.values, [2])

        _ = try await downloader.downloadRegion(request(1...1)) { _ in }
        XCTAssertEqual(StubTileServer.requests.filter { $0 == zoomOneTiles[0] }.count, 2)
    }

    /// A server or its CDN may send an error page with status 200 (#142). It is not a tile: it
    /// is tried again like an empty answer, then left out, and neither stored nor cached.
    func testAPageAnsweredWithSuccessIsNotATile() async throws {
        let page = StubTileServer.Answer.status(
            200, contentType: "text/html", body: Data("<html>error</html>".utf8)
        )
        StubTileServer.queue(Array(repeating: page, count: 4), for: zoomOneTiles[0])
        let downloader = makeDownloader()

        let download = try await downloader.downloadRegion(request(1...1)) { _ in }
        XCTAssertEqual(download.storedTiles, 3)
        XCTAssertEqual(
            download.missingTilesNote,
            "1 of 4 map tiles could not be downloaded. The map server did not send a map image. "
                + "OpenHiker keeps trying to get them while it is open."
        )
        XCTAssertEqual(waits.values, [2, 4, 8])

        _ = try await downloader.downloadRegion(request(1...1)) { _ in }
        XCTAssertEqual(StubTileServer.requests.filter { $0 == zoomOneTiles[0] }.count, 5)
    }

    /// A request that took as long as the session's resource timeout waited for a connection.
    /// One that seems to have taken much longer was held up by a suspended app.
    func testOnlyARequestThatLastedTheResourceTimeoutWaitedForAConnection() {
        func waited(_ seconds: Int) -> Bool {
            TileDownloader.waitedForConnection(took: .seconds(seconds), resourceTimeout: .seconds(300))
        }
        XCTAssertFalse(waited(30))
        XCTAssertTrue(waited(300))
        XCTAssertTrue(waited(359))
        XCTAssertFalse(waited(360))
        XCTAssertFalse(waited(900))
    }

    /// The session waits for a connection up to its resource timeout. Four such waits per
    /// tile would keep an offline user waiting for 20 minutes.
    func testATileIsNotTriedAgainOnceTheResourceTimeoutIsUsedUp() async throws {
        StubTileServer.queue([.silence], for: worldTile)
        let downloader = makeDownloader(resourceTimeout: 0.5)
        let error = await errorThrown { try await downloader.downloadRegion(request(0...0)) { _ in } }
        XCTAssertEqual((error as? URLError)?.code, .timedOut)
        XCTAssertEqual(StubTileServer.requests.count, 1)
    }

    /// A cancel during a request ends the download without a retry and deletes its file.
    func testACancelledDownloadStopsAndLeavesNoFile() async throws {
        StubTileServer.queue([.silence], for: worldTile)
        let asked = expectation(description: "the tile is asked for")
        StubTileServer.onRequest = { asked.fulfill() }
        let downloader = makeDownloader()
        let region = request(0...0)
        let task = Task { try await downloader.downloadRegion(region) { _ in } }
        await fulfillment(of: [asked], timeout: 5)

        task.cancel()

        let error = await errorThrown { try await task.value }
        XCTAssertTrue(error is CancellationError, "\(String(describing: error))")
        XCTAssertEqual(StubTileServer.requests.count, 1)
        XCTAssertEqual(try regionFiles(), [])
        XCTAssertTrue(leftAlone.values.isEmpty, "the server did nothing wrong")
    }

    /// No request is made for cached tiles, so none can report the cancel.
    func testACancelledDownloadOfCachedTilesLeavesNoFile() async throws {
        let downloader = makeDownloader()
        let region = request(0...0)
        let first = try await downloader.downloadRegion(region) { _ in }

        let task = Task {
            withUnsafeCurrentTask { $0?.cancel() }
            return try await downloader.downloadRegion(region) { _ in }
        }

        let error = await errorThrown { try await task.value }
        XCTAssertTrue(error is CancellationError, "\(String(describing: error))")
        XCTAssertEqual(try regionFiles(), [first.fileURL.lastPathComponent])
    }

    // MARK: - completeRegion

    /// The list entry of a downloaded region.
    private func region(_ download: RegionTileDownload, _ zoomLevels: ClosedRange<Int>) -> Region {
        RegionStorage(documentsDirectory: tempDir).createRegion(from: request(zoomLevels), download: download)
    }

    /// The northern tiles of zoom level 1. Only one row of tiles, so that a mix-up of the two
    /// ways to count rows shows.
    private var gaps: [String] { [zoomOneTiles[0], zoomOneTiles[2]] }

    /// Downloads zoom levels 0 and 1 while the server is too busy for the ``gaps``.
    private func downloadWithTwoGaps() async throws -> RegionTileDownload {
        for path in gaps {
            StubTileServer.queue(Array(repeating: .status(503), count: 4), for: path)
        }
        let download = try await makeDownloader().downloadRegion(request(0...1)) { _ in }
        XCTAssertEqual(download.storedTiles, 3)
        XCTAssertEqual(download.pendingTiles, 2)
        StubTileServer.reset()
        return download
    }

    /// The tiles in a region file.
    private func tiles(in file: URL) throws -> Set<TileCoordinate> {
        let store = TileStore(path: file.path)
        try store.open()
        defer { store.close() }
        return try store.storedTiles()
    }

    /// Only the missing tiles are asked for. They are added to a copy; the region's own file
    /// may be open in a map or on its way to the watch.
    func testCompletingARegionFetchesOnlyTheMissingTiles() async throws {
        let first = try await downloadWithTwoGaps()
        let completed = try await makeDownloader().completeRegion(region(first, 0...1), fileURL: first.fileURL)

        XCTAssertEqual(StubTileServer.requests.sorted(), gaps)
        XCTAssertEqual(completed.storedTiles, 5)
        XCTAssertEqual(completed.pendingTiles, 0)
        XCTAssertNil(completed.missingTilesNote)
        XCTAssertNotEqual(completed.fileURL, first.fileURL)
        XCTAssertEqual(try tiles(in: completed.fileURL).count, 5)
        XCTAssertEqual(try tiles(in: first.fileURL).count, 3)
    }

    /// A map that is on screen when the file is replaced shows the old tiles and the new ones.
    func testACompletedFileReplacesOneThatIsOpen() async throws {
        let first = try await downloadWithTwoGaps()
        let storage = RegionStorage(documentsDirectory: tempDir)
        let listed = region(first, 0...1)
        try storage.saveRegion(listed)
        let open = TileStore(path: first.fileURL.path)
        try open.open()
        defer { open.close() }

        let completed = try await makeDownloader().completeRegion(listed, fileURL: first.fileURL)
        XCTAssertEqual(try storage.saveCompletedTiles(completed, for: listed.id)?.pendingTiles, 0)

        XCTAssertEqual(try open.getTile(TileCoordinate(x: 0, y: 0, z: 0)), StubTileServer.tile)
        XCTAssertEqual(try open.getTile(TileCoordinate(x: 0, y: 0, z: 1)), StubTileServer.tile)
        XCTAssertEqual(try tiles(in: first.fileURL).count, 5)
    }

    /// SQLite learns a moment late that its file was replaced, and reads the old one until then.
    /// It is never told when a link is pointed at another file, so here that moment does not end.
    func testATileIsFoundBeforeSQLiteKnowsThatItsFileWasReplaced() throws {
        let added = TileCoordinate(x: 0, y: 0, z: 1)
        let old = tempDir.appendingPathComponent("old"), new = tempDir.appendingPathComponent("new")
        try WritableTileStore(path: old.path, metadata: [:]).close()
        let store = try WritableTileStore(path: new.path, metadata: [:])
        try store.insertTile(added, data: StubTileServer.tile)
        store.close()
        let link = tempDir.appendingPathComponent("link")
        try FileManager.default.createSymbolicLink(at: link, withDestinationURL: old)
        let open = TileStore(path: link.path)
        try open.open()
        defer { open.close() }
        XCTAssertThrowsError(try open.getTile(added))

        try FileManager.default.removeItem(at: link)
        try FileManager.default.createSymbolicLink(at: link, withDestinationURL: new)

        XCTAssertEqual(try open.getTile(added), StubTileServer.tile)
    }

    /// If the app is ended while it writes, SQLite's journal stays behind. Played back into the
    /// next copy it would damage it, and that copy would replace the region's good file.
    func testWhatAnEndedAttemptLeftBehindDoesNotDamageTheNextCopy() async throws {
        let first = try await downloadWithTwoGaps()
        let copies = tempDir.appendingPathComponent("RegionCompletion", isDirectory: true)
        try FileManager.default.createDirectory(at: copies, withIntermediateDirectories: true)
        let leftover = copies.appendingPathComponent(first.fileURL.lastPathComponent)
        let journal = URL(fileURLWithPath: leftover.path + "-journal")
        let store = try WritableTileStore(path: leftover.path, metadata: [:])
        try store.beginTransaction()
        // More than SQLite keeps in memory, so it writes the journal before the commit
        for x in 0..<8 {
            try store.insertTile(TileCoordinate(x: x, y: 0, z: 3), data: Data(repeating: 1, count: 2_000_000))
        }
        let journalData = try Data(contentsOf: journal)
        XCTAssertEqual(journalData.first, 0xD9, "SQLite would not play this journal back")
        store.close()
        try journalData.write(to: journal)

        let completed = try await makeDownloader().completeRegion(region(first, 0...1), fileURL: first.fileURL)

        XCTAssertEqual(completed.storedTiles, 5)
        XCTAssertEqual(try tiles(in: completed.fileURL).count, 5)
    }

    /// A tile the server refuses for good is not worth another try, one it is too busy for is.
    func testCompletingARegionKeepsWhatItGotAndCountsWhatIsLeft() async throws {
        let first = try await downloadWithTwoGaps()
        StubTileServer.queue([.status(404)], for: zoomOneTiles[0])
        let refused = try await makeDownloader().completeRegion(region(first, 0...1), fileURL: first.fileURL)
        XCTAssertEqual(refused.storedTiles, 4)
        XCTAssertEqual(refused.pendingTiles, 0)

        StubTileServer.queue(Array(repeating: .status(503), count: 4), for: zoomOneTiles[0])
        let busy = try await makeDownloader().completeRegion(region(first, 0...1), fileURL: first.fileURL)
        XCTAssertEqual(busy.storedTiles, 4)
        XCTAssertEqual(busy.pendingTiles, 1)
    }

    /// A block of tiles the server always fails for ends an attempt early. It must not keep the
    /// tiles after it, higher zoom levels included, from ever being asked for (#145).
    func testACompletionReachesTheTilesBehindABlockThatAlwaysFails() async throws {
        let file = tempDir.appendingPathComponent("empty.mbtiles")
        try WritableTileStore(
            path: file.path, metadata: ["attribution": TileDownloader.TileServer.osmTopo.attribution]
        ).close()
        let empty = Region(
            name: "Empty", boundingBox: request(3...4).boundingBox, zoomLevels: 3...4, tileCount: 0,
            fileSizeBytes: 0
        )
        // As many as the downloader asks for in one batch
        let broken = (paths(zoom: 3) + paths(zoom: 4)).prefix(150)
        breakTheServer(for: broken)

        let completed = try await makeDownloader(minRequestInterval: .milliseconds(1))
            .completeRegion(empty, fileURL: file)
        XCTAssertEqual(completed.storedTiles, completed.totalTiles - broken.count)
    }

    /// Without a network there is nothing to add, but the region is still to be completed.
    func testCompletingARegionWithoutANetworkChangesNothing() async throws {
        let first = try await downloadWithTwoGaps()
        cutTheNetwork(for: zoomOneTiles)
        let completed = try await makeDownloader().completeRegion(region(first, 0...1), fileURL: first.fileURL)
        XCTAssertEqual(completed.storedTiles, 3)
        XCTAssertEqual(completed.pendingTiles, 2)
    }

    /// A complete region needs no request and no copy.
    func testCompletingACompleteRegionAsksForNothing() async throws {
        let first = try await makeDownloader().downloadRegion(request(0...1)) { _ in }
        StubTileServer.reset()
        let completed = try await makeDownloader().completeRegion(region(first, 0...1), fileURL: first.fileURL)
        XCTAssertEqual(completed.fileURL, first.fileURL)
        XCTAssertEqual(completed.pendingTiles, 0)
        XCTAssertEqual(StubTileServer.requests, [])
    }

    /// A file that does not name one of the app's servers cannot be completed.
    func testARegionOfAnUnknownMapSourceHasNothingLeftToGet() async throws {
        let file = tempDir.appendingPathComponent("foreign.mbtiles")
        let store = try WritableTileStore(path: file.path, metadata: ["attribution": "Somebody else"])
        try store.insertTile(TileCoordinate(x: 0, y: 0, z: 0), data: StubTileServer.tile)
        // Older versions of the app stored an empty answer as if it were the tile
        try store.insertTile(TileCoordinate(x: 0, y: 0, z: 1), data: Data())
        store.close()
        let foreign = Region(
            name: "Foreign", boundingBox: request(0...1).boundingBox, zoomLevels: 0...1, tileCount: 2,
            fileSizeBytes: 0
        )

        let completed = try await makeDownloader().completeRegion(foreign, fileURL: file)
        XCTAssertEqual(completed.storedTiles, 1)
        XCTAssertEqual(completed.pendingTiles, 0)
        XCTAssertEqual(StubTileServer.requests, [])
    }

    /// The error of a damaged region file says so, whichever part is damaged (#150). Else the
    /// user could not be told to delete the region.
    func testCompletingADamagedRegionSaysThatItIsDamaged() async throws {
        let first = try await downloadWithTwoGaps()
        let listed = region(first, 0...1)
        let intact = try Data(contentsOf: first.fileURL)
        let pageSize = Int(intact[16]) << 8 + Int(intact[17])
        let garbage = Data(repeating: 0x5A, count: pageSize)
        let damagedFiles = [
            "header": garbage + intact.dropFirst(pageSize),
            "pages": intact.prefix(pageSize) + Data(repeating: 0x5A, count: intact.count - pageSize),
            "empty": Data()
        ]
        var problems: [String: String] = [:]
        for (part, data) in damagedFiles {
            try data.write(to: first.fileURL)
            let error = await errorThrown {
                try await makeDownloader().completeRegion(listed, fileURL: first.fileURL)
            }
            problems[part] = await RegionCompleter.problem(try XCTUnwrap(error))
        }
        let damaged = "The map file of this region is damaged. Delete the region and download it again."
        XCTAssertEqual(problems, ["header": damaged, "pages": damaged, "empty": damaged])
        XCTAssertEqual(StubTileServer.requests, [])
    }

    /// The user's download comes first; the completion goes on at its next attempt.
    func testACompletionGivesWayToADownload() async throws {
        let first = try await downloadWithTwoGaps()
        StubTileServer.queue([.silence], for: "/2/0/0.png")
        let asked = expectation(description: "the download runs")
        asked.assertForOverFulfill = false
        StubTileServer.onRequest = { asked.fulfill() }
        let downloader = makeDownloader()
        let other = request(2...2)
        let download = Task { try await downloader.downloadRegion(other) { _ in } }
        await fulfillment(of: [asked], timeout: 5)

        let completed = try await makeDownloader().completeRegion(region(first, 0...1), fileURL: first.fileURL)

        XCTAssertEqual(completed.pendingTiles, 2)
        XCTAssertNil(completed.pendingCause, "giving way is no reason for the region list")
        XCTAssertEqual(StubTileServer.requests.filter { $0.hasPrefix("/1/") }, [])
        download.cancel()
        _ = await download.result
    }

    /// Lets the first of the ``gaps`` fail once and runs `event` before it is tried again.
    /// Expects that the completion then asks for it no more.
    private func assertACompletionEnds(
        _ first: RegionTileDownload, on event: @escaping @Sendable () async throws -> Void, line: UInt = #line
    ) async throws {
        StubTileServer.queue([.status(503)], for: gaps[0])
        let completed = try await makeDownloader(beforeWait: event)
            .completeRegion(region(first, 0...1), fileURL: first.fileURL)
        XCTAssertEqual(StubTileServer.requests.filter { $0 == gaps[0] }.count, 1, line: line)
        XCTAssertGreaterThanOrEqual(completed.pendingTiles, 1, line: line)
        XCTAssertNil(completed.pendingCause, line: line)
    }

    /// A completion that runs already gives way too.
    func testARunningCompletionGivesWayToADownload() async throws {
        let first = try await downloadWithTwoGaps()
        StubTileServer.queue([.silence], for: "/2/0/0.png")
        let downloader = makeDownloader()
        let other = request(2...2)
        let downloads = Recorder<Task<RegionTileDownload, Error>>()
        try await assertACompletionEnds(first, on: {
            downloads.append(Task { try await downloader.downloadRegion(other) { _ in } })
            let deadline = ContinuousClock.now + .seconds(5)
            while !StubTileServer.requests.contains("/2/0/0.png"), ContinuousClock.now < deadline {
                try await Task.sleep(for: .milliseconds(5))
            }
        })
        for download in downloads.values {
            download.cancel()
            _ = await download.result
        }
    }

    /// Nobody needs the tiles of a region the user deleted.
    func testACompletionEndsWhenItsRegionIsDeleted() async throws {
        let first = try await downloadWithTwoGaps()
        try await assertACompletionEnds(first, on: { try FileManager.default.removeItem(at: first.fileURL) })
    }

    /// A cancelled completion leaves the region's file as it was and no copy behind.
    func testACancelledCompletionLeavesNoCopy() async throws {
        let first = try await downloadWithTwoGaps()
        let listed = region(first, 0...1)
        let downloader = makeDownloader()
        let task = Task {
            withUnsafeCurrentTask { $0?.cancel() }
            return try await downloader.completeRegion(listed, fileURL: first.fileURL)
        }
        let error = await errorThrown { try await task.value }
        XCTAssertTrue(error is CancellationError, "\(String(describing: error))")
        XCTAssertEqual(try tiles(in: first.fileURL).count, 3)
        let copies = tempDir.appendingPathComponent("RegionCompletion").path
        XCTAssertEqual(try FileManager.default.contentsOfDirectory(atPath: copies), [])
    }

    /// A completion that ends by a throw while it waits for the server tells how long the
    /// pause lasts, as a download does (#165).
    func testACompletionThatThrowsTellsThePauseThatIsLeft() async throws {
        let first = try await downloadWithTwoGaps()
        let listed = region(first, 0...1)
        for path in gaps { StubTileServer.queue([.status(429, retryAfter: "30")], for: path) }
        let downloader = makeDownloader(beforeWait: { throw CancellationError() })
        let error = await errorThrown { try await downloader.completeRegion(listed, fileURL: first.fileURL) }
        XCTAssertTrue(error is CancellationError, "\(String(describing: error))")
        XCTAssertEqual(leftAlone.values.map(\.pause), [30])
        XCTAssertEqual(leftAlone.values.map(\.endedRequests), [false])
    }
}

/// A clock that stands still until it is moved, for use from any thread.
private final class TestClock: @unchecked Sendable {
    /// Guards `instant`.
    private let lock = NSLock()
    /// The time the clock shows.
    private var instant = ContinuousClock.now

    /// The current time.
    var now: ContinuousClock.Instant { lock.withLock { instant } }

    /// Moves the clock forward.
    func advance(by seconds: TimeInterval) { lock.withLock { instant += .seconds(seconds) } }
}

/// Collects values from any thread.
private final class Recorder<Value>: @unchecked Sendable {
    /// Guards `stored`.
    private let lock = NSLock()
    /// The values, in the order they were added.
    private var stored: [Value] = []

    /// The values collected so far.
    var values: [Value] { lock.withLock { stored } }

    /// Adds a value.
    func append(_ value: Value) { lock.withLock { stored.append(value) } }
}

/// Answers the requests of a `URLSession` in place of a tile server.
///
/// Each path has a queue of answers. A path whose queue is empty gets ``tile`` as `image/png`.
private final class StubTileServer: URLProtocol, @unchecked Sendable {
    /// One answer of the server.
    enum Answer {
        /// An answer with this status. It has an empty body and no `Content-Type` unless they
        /// are given.
        case status(Int, retryAfter: String? = nil, contentType: String? = nil, body: Data = Data())
        /// The request fails without an answer.
        case error(URLError.Code)
        /// Nothing happens until the request times out or is cancelled.
        case silence
    }

    /// The image data of every tile.
    static let tile = Data("the image data of a tile".utf8)

    /// Guards the three properties below.
    private static let lock = NSLock()
    /// The answers still queued for each path.
    private static var answers: [String: [Answer]] = [:]
    /// The paths asked for, in order.
    private static var asked: [String] = []
    /// Storage of ``onRequest``.
    private static var requestHandler: (() -> Void)?

    /// The paths asked for so far.
    static var requests: [String] { lock.withLock { asked } }

    /// Called for each request, before it is answered.
    static var onRequest: (() -> Void)? {
        get { lock.withLock { requestHandler } }
        set { lock.withLock { requestHandler = newValue } }
    }

    /// Forgets all answers and requests.
    static func reset() {
        lock.withLock {
            answers = [:]
            asked = []
            requestHandler = nil
        }
    }

    /// Queues `newAnswers` for the tile at `path`.
    static func queue(_ newAnswers: [Answer], for path: String) {
        lock.withLock { answers[path, default: []] += newAnswers }
    }

    /// Takes every request, so none reaches the network.
    override class func canInit(with request: URLRequest) -> Bool { true }
    /// Requests need no change.
    override class func canonicalRequest(for request: URLRequest) -> URLRequest { request }
    /// Nothing to stop: every answer is handed over at once.
    override func stopLoading() {}

    /// Records the request and gives the next queued answer for its path.
    override func startLoading() {
        guard let url = request.url else { return }
        let answer: Answer? = Self.lock.withLock {
            Self.asked.append(url.path)
            guard Self.answers[url.path]?.isEmpty == false else { return nil }
            return Self.answers[url.path]?.removeFirst()
        }
        Self.onRequest?()
        switch answer {
        case nil: respond(200, headers: ["Content-Type": "image/png"], body: Self.tile, to: url)
        case .status(let code, let retryAfter, let contentType, let body):
            let headers = ["Retry-After": retryAfter, "Content-Type": contentType].compactMapValues { $0 }
            respond(code, headers: headers, body: body, to: url)
        case .error(let code): client?.urlProtocol(self, didFailWithError: URLError(code))
        case .silence: break
        }
    }

    /// Hands a complete answer to the session.
    private func respond(_ status: Int, headers: [String: String], body: Data, to url: URL) {
        guard let response = HTTPURLResponse(
            url: url, statusCode: status, httpVersion: nil, headerFields: headers
        ) else { return }
        client?.urlProtocol(self, didReceive: response, cacheStoragePolicy: .notAllowed)
        client?.urlProtocol(self, didLoad: body)
        client?.urlProtocolDidFinishLoading(self)
    }
}
