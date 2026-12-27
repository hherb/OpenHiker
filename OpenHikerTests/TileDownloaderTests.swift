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

    /// Path of the only tile of zoom level 0.
    private let worldTile = "/0/0/0.png"

    /// Paths of the four tiles of zoom level 1.
    private let zoomOneTiles = ["/1/0/0.png", "/1/0/1.png", "/1/1/0.png", "/1/1/1.png"]

    override func setUpWithError() throws {
        tempDir = FileManager.default.temporaryDirectory
            .appendingPathComponent("TileDownloaderTests-\(UUID().uuidString)", isDirectory: true)
        try FileManager.default.createDirectory(at: tempDir, withIntermediateDirectories: true)
        StubTileServer.reset()
    }

    override func tearDownWithError() throws {
        try? FileManager.default.removeItem(at: tempDir)
    }

    /// A downloader that asks ``StubTileServer`` and keeps its files in `tempDir`.
    ///
    /// - Parameter resourceTimeout: Longest time one request may take, or `nil` for the app's own.
    private func makeDownloader(resourceTimeout: TimeInterval? = nil) -> TileDownloader {
        let configuration = TileDownloader.makeSessionConfiguration()
        configuration.protocolClasses = [StubTileServer.self]
        if let resourceTimeout { configuration.timeoutIntervalForResource = resourceTimeout }
        return TileDownloader(
            configuration: configuration,
            documentsDirectory: tempDir,
            cachesDirectory: tempDir,
            sleep: { [waits] in waits.append($0) }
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

    func testTheWaitDoublesWithEachAttempt() {
        let delays = (0...2).map { TileDownloader.tileRetryDelay(attempt: $0, status: 503, retryAfter: nil) }
        XCTAssertEqual(delays, [2, 4, 8])
    }

    func testTheFourthFailureIsTheLast() {
        XCTAssertNil(TileDownloader.tileRetryDelay(attempt: 3, status: 503, retryAfter: nil))
    }

    func testFailuresThatMayChangeAreTriedAgain() {
        for status in [nil, 200, 204, 408, 429, 500, 502, 503, 504] {
            XCTAssertEqual(
                TileDownloader.tileRetryDelay(attempt: 0, status: status, retryAfter: nil), 2,
                "status \(String(describing: status))"
            )
        }
    }

    func testAnswersThatWillNotChangeAreNotAskedForAgain() {
        for status in [301, 304, 400, 401, 403, 404, 410, 418] {
            XCTAssertNil(
                TileDownloader.tileRetryDelay(attempt: 0, status: status, retryAfter: 1), "status \(status)"
            )
        }
    }

    func testOnlyALongerServerWaitReplacesTheBackoff() {
        XCTAssertEqual(TileDownloader.tileRetryDelay(attempt: 0, status: 429, retryAfter: 5), 5)
        XCTAssertEqual(TileDownloader.tileRetryDelay(attempt: 0, status: 503, retryAfter: 60), 60)
        XCTAssertEqual(TileDownloader.tileRetryDelay(attempt: 1, status: 429, retryAfter: 1), 4)
    }

    func testAServerWaitOfMoreThanAMinuteGivesTheTileUp() {
        XCTAssertNil(TileDownloader.tileRetryDelay(attempt: 0, status: 429, retryAfter: 61))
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

    func testRetryAfterIsReadAsSecondsOrAsADate() throws {
        XCTAssertEqual(try readRetryAfter("120"), 120)
        XCTAssertEqual(try readRetryAfter("Thu, 01 Jan 1970 00:01:30 GMT"), 60)
    }

    func testARetryAfterInThePastIsNoWait() throws {
        XCTAssertEqual(try readRetryAfter("-5"), 0)
        XCTAssertEqual(try readRetryAfter("Thu, 01 Jan 1970 00:00:10 GMT"), 0)
    }

    func testAMissingOrUnreadableRetryAfterIsNil() throws {
        XCTAssertNil(try readRetryAfter(nil))
        XCTAssertNil(try readRetryAfter("soon"))
        XCTAssertNil(try readRetryAfter("nan"))
    }

    // MARK: - downloadRegion: retries

    func testServerErrorsAreRetriedWithADoublingWait() async throws {
        let download = try await downloadWorldTile(after: .status(503), .status(500))
        XCTAssertEqual(download.storedTiles, 1)
        XCTAssertEqual(waits.values, [2, 4])
    }

    func testANetworkErrorIsRetried() async throws {
        let download = try await downloadWorldTile(after: .error(.networkConnectionLost))
        XCTAssertEqual(download.storedTiles, 1)
        XCTAssertEqual(waits.values, [2])
    }

    func testAnEmptyTileIsRetried() async throws {
        let download = try await downloadWorldTile(after: .status(200))
        XCTAssertEqual(download.storedTiles, 1)
        XCTAssertEqual(waits.values, [2])
    }

    func testTheServersRetryAfterIsWaitedOutForOneAttempt() async throws {
        _ = try await downloadWorldTile(after: .status(429, retryAfter: "5"), .status(500))
        XCTAssertEqual(waits.values, [5, 4])
    }

    /// `URLSession`'s own cache could answer the retry of an empty tile with the empty tile.
    func testTheSessionKeepsNoHTTPCache() {
        XCTAssertNil(TileDownloader.makeSessionConfiguration().urlCache)
    }

    // MARK: - downloadRegion: missing tiles

    func testARefusedTileIsAskedForOnceAndCounted() async throws {
        StubTileServer.queue([.status(404)], for: zoomOneTiles[0])
        StubTileServer.queue([.status(403)], for: zoomOneTiles[1])
        StubTileServer.queue([.status(429, retryAfter: "3600")], for: zoomOneTiles[2])

        let progress = Recorder<RegionDownloadProgress>()
        let download = try await makeDownloader().downloadRegion(request(0...1)) { progress.append($0) }

        XCTAssertEqual(StubTileServer.requests.count, 5)
        XCTAssertEqual(waits.values, [])
        XCTAssertEqual(download.totalTiles, 5)
        XCTAssertEqual(download.storedTiles, 2)
        XCTAssertEqual(download.missingTilesNote, "3 of 5 map tiles could not be downloaded.")
        XCTAssertEqual(progress.values.last?.downloadedTiles, 2)
        XCTAssertEqual(progress.values.last?.isComplete, true)
    }

    func testATileThatFailsFourTimesIsGivenUp() async throws {
        StubTileServer.queue(Array(repeating: .status(500), count: 4), for: zoomOneTiles[0])
        let download = try await makeDownloader().downloadRegion(request(1...1)) { _ in }
        XCTAssertEqual(download.storedTiles, 3)
        XCTAssertEqual(waits.values, [2, 4, 8])
    }

    func testACompleteRegionHasNoNoteAndHoldsTheTiles() async throws {
        let download = try await makeDownloader().downloadRegion(request(0...1)) { _ in }

        XCTAssertNil(download.missingTilesNote)
        let store = TileStore(path: download.fileURL.path)
        try store.open()
        defer { store.close() }
        XCTAssertEqual(try store.getTile(TileCoordinate(x: 1, y: 0, z: 1)), StubTileServer.tile)
        XCTAssertEqual(store.metadata?.name, "World")
    }

    func testADownloadWithoutAnyTileFailsAndLeavesNoFile() async throws {
        StubTileServer.queue([.status(404)], for: worldTile)
        let error = await errorThrown { try await makeDownloader().downloadRegion(request(0...0)) { _ in } }
        XCTAssertEqual(error?.localizedDescription, "None of the 1 map tiles could be downloaded.")
        XCTAssertEqual(try regionFiles(), [])
    }

    // MARK: - downloadRegion: tile cache

    func testCachedTilesAreNotAskedForAgain() async throws {
        let downloader = makeDownloader()
        _ = try await downloader.downloadRegion(request(0...1)) { _ in }
        let again = try await downloader.downloadRegion(request(0...1)) { _ in }
        XCTAssertEqual(again.storedTiles, 5)
        XCTAssertEqual(StubTileServer.requests.count, 5)
    }

    /// Versions before #135 cached an empty answer as if it were the tile.
    func testAnEmptyCachedTileIsFetched() async throws {
        let folder = tempDir.appendingPathComponent("TileCache/OpenTopoMap/0/0", isDirectory: true)
        try FileManager.default.createDirectory(at: folder, withIntermediateDirectories: true)
        try Data().write(to: folder.appendingPathComponent("0.png"))
        _ = try await downloadWorldTile()
        XCTAssertEqual(StubTileServer.requests, [worldTile])
    }

    // MARK: - downloadRegion: network outage and cancel

    func testATileWithoutAnAnswerDoesNotEndTheDownload() async throws {
        StubTileServer.queue(Array(repeating: .error(.timedOut), count: 4), for: zoomOneTiles[0])
        let download = try await makeDownloader().downloadRegion(request(1...1)) { _ in }
        XCTAssertEqual(download.storedTiles, 3)
    }

    func testAnOutageEndsTheDownloadAndLeavesNoFile() async throws {
        for path in zoomOneTiles {
            StubTileServer.queue(Array(repeating: .error(.notConnectedToInternet), count: 4), for: path)
        }
        let error = await errorThrown { try await makeDownloader().downloadRegion(request(0...1)) { _ in } }
        XCTAssertEqual((error as? URLError)?.code, .notConnectedToInternet)
        XCTAssertEqual(try regionFiles(), [])
    }

    /// Tiles from the cache say nothing about the network.
    func testAnOutageIsSeenWhenTheOtherTilesAreCached() async throws {
        let downloader = makeDownloader()
        StubTileServer.queue([.status(404)], for: zoomOneTiles[0])
        _ = try await downloader.downloadRegion(request(1...1)) { _ in }

        StubTileServer.queue(Array(repeating: .error(.notConnectedToInternet), count: 4), for: zoomOneTiles[0])
        let error = await errorThrown { try await downloader.downloadRegion(request(1...1)) { _ in } }
        XCTAssertEqual((error as? URLError)?.code, .notConnectedToInternet)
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
}

/// Collects values from any thread.
private final class Recorder<Value>: @unchecked Sendable {
    private let lock = NSLock()
    private var stored: [Value] = []

    /// The values collected so far.
    var values: [Value] { lock.withLock { stored } }

    /// Adds a value.
    func append(_ value: Value) { lock.withLock { stored.append(value) } }
}

/// Answers the requests of a `URLSession` in place of a tile server.
///
/// Each path has a queue of answers. A path whose queue is empty gets ``tile``.
private final class StubTileServer: URLProtocol, @unchecked Sendable {
    /// One answer of the server.
    enum Answer {
        /// An answer without a body.
        case status(Int, retryAfter: String? = nil)
        /// The request fails without an answer.
        case error(URLError.Code)
        /// Nothing happens until the request times out or is cancelled.
        case silence
    }

    /// The image data of every tile.
    static let tile = Data("the image data of a tile".utf8)

    private static let lock = NSLock()
    private static var answers: [String: [Answer]] = [:]
    private static var asked: [String] = []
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

    override class func canInit(with request: URLRequest) -> Bool { true }
    override class func canonicalRequest(for request: URLRequest) -> URLRequest { request }
    override func stopLoading() {}

    override func startLoading() {
        guard let url = request.url else { return }
        let answer: Answer? = Self.lock.withLock {
            Self.asked.append(url.path)
            guard Self.answers[url.path]?.isEmpty == false else { return nil }
            return Self.answers[url.path]?.removeFirst()
        }
        Self.onRequest?()
        switch answer {
        case nil: respond(200, headers: [:], body: Self.tile, to: url)
        case .status(let code, let retryAfter):
            respond(code, headers: retryAfter.map { ["Retry-After": $0] } ?? [:], body: Data(), to: url)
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
