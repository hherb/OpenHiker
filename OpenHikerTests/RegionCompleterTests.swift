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

import SQLite3
import XCTest
@testable import OpenHiker

/// Tests when ``RegionCompleter`` tries to complete which regions, and what it does with the
/// result. A closure stands in for the downloader; the waits are recorded, not waited out.
@MainActor
final class RegionCompleterTests: XCTestCase {

    /// Stands in for the Documents directory; removed in `tearDown`.
    private var tempDir: URL!

    /// Holds the test's regions.
    private var storage: RegionStorage!

    /// The waits before the attempts, in seconds.
    private var waits: [TimeInterval] = []

    /// The time the completer sees. It moves only when the completer waits.
    private var clock = ContinuousClock.now

    /// The names of the regions the completer tried to complete, in order.
    private var tried: [String] = []

    /// Whether the waits never end. Otherwise they take no time.
    private var waitsForEver = false

    /// The names of the regions reported as completed.
    private var completed: [String] = []

    /// Creates an empty region storage.
    override func setUp() async throws {
        tempDir = FileManager.default.temporaryDirectory
            .appendingPathComponent("RegionCompleterTests-\(UUID().uuidString)", isDirectory: true)
        try FileManager.default.createDirectory(at: tempDir, withIntermediateDirectories: true)
        storage = RegionStorage(documentsDirectory: tempDir)
    }

    /// Removes the test's folder.
    override func tearDown() async throws {
        try? FileManager.default.removeItem(at: tempDir)
    }

    /// Lists a region with a map file. A larger `age` puts it further down the list. Without
    /// `pending` it is a region of an older version, which counted every tile as downloaded.
    @discardableResult
    private func addRegion(_ name: String, pending: Int?, age: TimeInterval = 0) throws -> Region {
        let area = BoundingBox(north: 47.1, south: 47, east: 11.1, west: 11)
        let region = Region(
            name: name,
            boundingBox: area,
            zoomLevels: 12...13,
            createdAt: Date(timeIntervalSince1970: 1_000_000 - age),
            tileCount: pending == nil ? area.estimateTileCount(zoomLevels: 12...13) : 10,
            fileSizeBytes: 5,
            pendingTiles: pending
        )
        try storage.saveRegion(region)
        try Data("tiles".utf8).write(to: storage.mbtilesURL(for: region))
        return region
    }

    /// The result of an attempt that leaves `pending` tiles, with a new file for the region.
    private func result(
        pending: Int, failure: TileFailure? = nil, serverWait: TimeInterval = 0, serverFailed: Bool = false
    ) throws -> RegionTileDownload {
        let copy = tempDir.appendingPathComponent("\(UUID().uuidString).mbtiles")
        try Data("more tiles".utf8).write(to: copy)
        return RegionTileDownload(
            fileURL: copy, totalTiles: 20, storedTiles: 20 - pending, pendingTiles: pending, failure: failure,
            serverWait: serverWait, serverFailed: serverFailed
        )
    }

    /// A completer whose attempts are answered by `complete`.
    private func makeCompleter(
        _ complete: @escaping (Region) async throws -> RegionTileDownload
    ) -> RegionCompleter {
        RegionCompleter(
            storage: storage,
            complete: { region, _ in
                self.tried.append(region.name)
                return try await complete(region)
            },
            sleep: {
                self.waits.append($0)
                if self.waitsForEver { try await Task.sleep(for: .seconds(3600)) }
                self.clock += .seconds($0)
                await Task.yield()
            },
            now: { self.clock },
            onCompleted: { self.completed.append($0.name) }
        )
    }

    /// Lets the completer work until `condition` holds; fails the test after half a minute.
    private func wait(until condition: () -> Bool, line: UInt = #line) async throws {
        let deadline = ContinuousClock.now + .seconds(30)
        while !condition() {
            guard ContinuousClock.now < deadline else { return XCTFail("timed out", line: line) }
            try await Task.sleep(for: .milliseconds(5))
        }
    }

    /// Each attempt may get some of the tiles; the next one follows after the interval.
    func testItTriesUntilNoTileIsLeft() async throws {
        try addRegion("Alps", pending: 9)
        var left = [4, 0]
        makeCompleter { _ in try self.result(pending: left.removeFirst()) }.start()
        try await wait(until: { self.completed == ["Alps"] })

        XCTAssertEqual(tried, ["Alps", "Alps"])
        XCTAssertEqual(waits, [RegionCompleter.retryInterval])
        XCTAssertEqual(storage.regions.first?.tileCount, 20)
        XCTAssertEqual(storage.regions.first?.pendingTiles, 0)
    }

    /// A region of an older version may lack tiles nobody counted, so its file is checked once.
    func testOnlyRegionsThatMayLackTilesAreTried() async throws {
        try addRegion("Complete", pending: 0)
        try addRegion("Old", pending: nil, age: 1)
        let lost = try addRegion("Lost file", pending: 5, age: 2)
        try FileManager.default.removeItem(at: storage.mbtilesURL(for: lost))
        makeCompleter {
            RegionTileDownload(
                fileURL: self.storage.mbtilesURL(for: $0), totalTiles: 10, storedTiles: 10, pendingTiles: 0,
                failure: nil, serverWait: 0
            )
        }.start()
        try await wait(until: { self.storage.regions.filter { $0.pendingTiles == 0 }.count == 2 })

        XCTAssertEqual(tried, ["Old"])
        // Nothing was added, so there is nothing to send to the watch
        XCTAssertEqual(completed, [])
    }

    /// One region that cannot be completed does not hold up the others.
    func testAFailureDoesNotStopTheOtherRegions() async throws {
        try addRegion("Broken", pending: 5)
        try addRegion("Fine", pending: 5, age: 1)
        var failures = 1
        makeCompleter { region in
            if region.name == "Broken", failures > 0 {
                failures -= 1
                throw URLError(.cannotOpenFile)
            }
            return try self.result(pending: 0)
        }.start()
        try await wait(until: { self.completed.count == 2 })
        XCTAssertEqual(tried, ["Broken", "Fine", "Broken"])
    }

    /// What keeps a region from being completed is kept for the region list, until an attempt
    /// works (#150). A region whose file is gone is not tried, but reported too.
    func testAProblemOnTheDeviceIsReportedUntilAnAttemptWorks() async throws {
        let full = try addRegion("Full disk", pending: 5)
        let lost = try addRegion("Lost file", pending: 5, age: 1)
        try FileManager.default.removeItem(at: storage.mbtilesURL(for: lost))
        waitsForEver = true
        var isFull = true
        let completer = makeCompleter { _ in
            if isFull { throw CocoaError(.fileWriteOutOfSpace) }
            return try self.result(pending: 5)
        }
        completer.start()
        try await wait(until: { !self.waits.isEmpty })
        XCTAssertEqual(tried, ["Full disk"])
        XCTAssertEqual(storage.completionProblems, [
            full.id: RegionCompleter.problem(CocoaError(.fileWriteOutOfSpace)),
            lost.id: RegionCompleter.problem(TileStoreError.fileNotFound(""))
        ])

        isFull = false
        completer.start()
        try await wait(until: { self.waits.count == 2 })
        XCTAssertEqual(Array(storage.completionProblems.keys), [lost.id])
    }

    /// The user is told to delete a region only if its map file is lost for good.
    func testTheTextOfAProblemSaysWhatToDo() {
        let full = "The missing map tiles cannot be added because the storage is full. "
            + "Free some space, and OpenHiker tries again."
        XCTAssertEqual(RegionCompleter.problem(CocoaError(.fileWriteOutOfSpace)), full)
        XCTAssertEqual(RegionCompleter.problem(POSIXError(.ENOSPC)), full)
        XCTAssertEqual(RegionCompleter.problem(TileStoreError.databaseError("", code: SQLITE_FULL)), full)

        XCTAssertEqual(
            RegionCompleter.problem(TileStoreError.fileNotFound("")),
            "The map file of this region is missing. Delete the region and download it again."
        )
        for code in [SQLITE_CORRUPT, SQLITE_NOTADB] {
            XCTAssertEqual(
                RegionCompleter.problem(TileStoreError.databaseError("", code: code)),
                "The map file of this region is damaged. Delete the region and download it again."
            )
        }
        XCTAssertEqual(
            RegionCompleter.problem(TileStoreError.databaseError("disk I/O error", code: SQLITE_IOERR)),
            "The missing map tiles could not be added. OpenHiker tries again later. (Database error: disk I/O error)"
        )
    }

    /// The region list says why the last attempt did not get the missing tiles (#162), but not
    /// if the reason is none the tiles to get have: a refusal, or a download that came first.
    func testTheReasonForMissingTilesIsKeptForTheRegionList() async throws {
        let region = try addRegion("Alps", pending: 9)
        waitsForEver = true
        var failures: [TileFailure?] = [
            TileDownloader.failure(status: 503, retryAfter: nil),
            TileDownloader.interrupted,
            TileDownloader.failure(status: nil, retryAfter: nil),
            TileDownloader.failure(status: 404, retryAfter: nil)
        ]
        let completer = makeCompleter { _ in try self.result(pending: 7, failure: failures.removeFirst()) }
        var notes: [String?] = []
        for attempt in 1...4 {
            completer.start()
            try await wait(until: { self.waits.count == attempt })
            notes.append(storage.completionProblems[region.id])
        }
        let goesOn = "OpenHiker keeps trying to get them while it is open."
        XCTAssertEqual(notes, [
            "7 map tiles are missing. The map server has a problem (HTTP 503). \(goesOn)",
            nil,
            "7 map tiles are missing. The map server could not be reached. \(goesOn)",
            nil
        ])
    }

    /// A server that asks for an hour is left alone, for the other regions too.
    func testAServerPauseIsWaitedOut() async throws {
        try addRegion("First", pending: 5)
        try addRegion("Second", pending: 5, age: 1)
        var isFirstAttempt = true
        let completer = makeCompleter { _ in
            defer { isFirstAttempt = false }
            return try self.result(pending: isFirstAttempt ? 5 : 0, serverWait: isFirstAttempt ? 3600 : 0)
        }
        completer.start()
        try await wait(until: { self.completed.count == 2 })
        XCTAssertEqual(tried, ["First", "First", "Second"])
        XCTAssertEqual(waits, [3600])
    }

    /// After a download that left tiles missing, the next attempt waits; opening the app
    /// starts one at once, unless the server is to be left alone.
    func testAnIncompleteDownloadPlansAnAttempt() async throws {
        try addRegion("Alps", pending: 5)
        waitsForEver = true
        let completer = makeCompleter { _ in try self.result(pending: 0) }
        completer.downloadEnded(try result(pending: 0))
        completer.downloadEnded(try result(pending: 5))
        try await wait(until: { !self.waits.isEmpty })
        XCTAssertEqual(waits, [RegionCompleter.retryInterval])
        XCTAssertEqual(tried, [])

        completer.start()
        try await wait(until: { self.completed == ["Alps"] })
        XCTAssertEqual(waits, [RegionCompleter.retryInterval])
        XCTAssertEqual(tried, ["Alps"])
    }

    /// A pause the server asked for during a download lasts, also if the app is opened while
    /// the download still builds its routing data.
    func testOpeningTheAppDoesNotEndTheServersPause() async throws {
        let region = try addRegion("Alps", pending: 5)
        waitsForEver = true
        let completer = makeCompleter { _ in try self.result(pending: 0) }
        let download = try result(pending: 5, serverWait: 3600)
        completer.tilesFetched(download)
        completer.start()
        try await wait(until: { self.waits.count == 1 })
        try storage.saveRegion(region) // The download lists its region now, without a note
        completer.downloadEnded(download)
        try await wait(until: { self.waits.count == 2 })
        XCTAssertEqual(storage.completionProblems[region.id], pauseNote)
        XCTAssertEqual(waits, [3600, 3600])
        XCTAssertEqual(tried, [])
    }

    /// A download that got no tile because of a pause leaves no region, but the pause counts.
    func testTheServersPauseCountsAfterAFailedDownload() async throws {
        try addRegion("Alps", pending: 5)
        waitsForEver = true
        let completer = makeCompleter { _ in try self.result(pending: 0) }
        completer.leaveServerAlone(for: 3600, rest: true)
        // A download cancelled meanwhile does not cut the longer pause
        completer.leaveServerAlone(for: 30, rest: false)
        completer.start()
        try await wait(until: { !self.waits.isEmpty })
        XCTAssertEqual(waits, [3600])
        XCTAssertEqual(tried, [])
    }

    /// A download that got no tile because of a short pause leaves the server alone for the
    /// interval too (#161).
    func testAShortPauseCountsAfterAFailedDownload() async throws {
        try addRegion("Alps", pending: 5)
        waitsForEver = true
        let completer = makeCompleter { _ in try self.result(pending: 0) }
        completer.leaveServerAlone(for: 60, rest: true)
        clock += .seconds(300)
        completer.start()
        try await wait(until: { !self.waits.isEmpty })
        XCTAssertEqual(waits, [RegionCompleter.retryInterval - 300])
        XCTAssertEqual(tried, [])
    }

    /// A download that was cancelled while it waited for the server leaves the rest of the
    /// pause behind (#165). The server did not end the requests, so the interval does not count.
    func testThePauseOfACancelledDownloadIsWaitedOut() async throws {
        try addRegion("Alps", pending: 5)
        let completer = makeCompleter { _ in try self.result(pending: 0) }
        completer.leaveServerAlone(for: 30, rest: false)
        completer.start()
        try await wait(until: { self.completed == ["Alps"] })
        XCTAssertEqual(waits, [30])
    }

    /// An attempt that ends by a throw after its server asked for a pause leaves the server
    /// alone too (#165), and the region list says why the regions after it were not tried (#166).
    func testThePauseOfAnAttemptThatThrewHoldsBackTheOtherRegions() async throws {
        try addRegion("First", pending: 5)
        let second = try addRegion("Second", pending: 5, age: 1)
        waitsForEver = true
        var completer: RegionCompleter!
        completer = makeCompleter { _ in
            // What the downloader does when it ends by a throw
            completer.leaveServerAlone(for: 3600, rest: true)
            throw CocoaError(.fileWriteOutOfSpace)
        }
        completer.start()
        try await wait(until: { !self.waits.isEmpty })
        XCTAssertEqual(tried, ["First"])
        XCTAssertEqual(waits, [3600])
        XCTAssertEqual(storage.completionProblems[second.id], pauseNote)
    }

    /// What the region list says during a pause about a region with 5 tiles to get.
    private let pauseNote = "5 map tiles are missing. A map server asked for a pause. "
        + "OpenHiker keeps trying to get them while it is open."

    /// The pause of a download the user started is named at once in place of an older reason
    /// (#166), but not in place of a problem on the device: the user has to solve that one.
    func testAPauseIsNamedInTheListButHidesNoProblemOnTheDevice() async throws {
        let listed = try addRegion("Alps", pending: 5)
        let onFullDisk = try addRegion("Full", pending: 5, age: 1)
        let gone = try addRegion("Gone", pending: 5, age: 2)
        try FileManager.default.removeItem(at: storage.mbtilesURL(for: gone))
        let completer = makeCompleter { region in
            if region.name == "Full" { throw CocoaError(.fileWriteOutOfSpace) }
            self.waitsForEver = true
            return try self.result(pending: 5)
        }
        completer.start()
        try await wait(until: { !self.waits.isEmpty })

        completer.leaveServerAlone(for: 3600, rest: true)
        XCTAssertEqual(storage.completionProblems[listed.id], pauseNote)
        XCTAssertEqual(
            storage.completionProblems[onFullDisk.id], RegionCompleter.problem(CocoaError(.fileWriteOutOfSpace))
        )
        XCTAssertEqual(
            storage.completionProblems[gone.id], RegionCompleter.problem(TileStoreError.fileNotFound(""))
        )
    }

    /// A region that arrived complete from another device while an attempt ran is not said to
    /// lack tiles when a server then asks for a pause: no attempt would correct that.
    func testAPauseIsNotNamedForARegionThatIsCompleteMeanwhile() async throws {
        try addRegion("First", pending: 5)
        var second = try addRegion("Second", pending: 5, age: 1)
        second.pendingTiles = 0
        let complete = second
        waitsForEver = true
        let completer = makeCompleter { _ in
            try self.storage.saveRegion(complete)
            return try self.result(pending: 5, serverWait: 3600)
        }
        completer.start()
        try await wait(until: { !self.waits.isEmpty })
        XCTAssertEqual(tried, ["First"])
        XCTAssertNil(storage.completionProblems[second.id])
    }

    /// A short pause that still lasts when a download returns is waited out too, although it
    /// did not end the requests.
    func testAPauseThatDidNotEndTheRequestsIsWaitedOut() async throws {
        try addRegion("Alps", pending: 5)
        let completer = makeCompleter { _ in try self.result(pending: 0) }
        var download = try result(pending: 5)
        download.pauseLeft = 50
        completer.tilesFetched(download)
        completer.start()
        try await wait(until: { self.completed == ["Alps"] })
        XCTAssertEqual(waits, [50])
    }

    /// A server that asks for a pause of a month is asked again after five hours (#166).
    func testAPauseIsRememberedForFiveHoursAtMost() async throws {
        try addRegion("Alps", pending: 5)
        waitsForEver = true
        let completer = makeCompleter { _ in try self.result(pending: 0) }
        completer.tilesFetched(try result(pending: 5, serverWait: 30 * 24 * 3600))
        completer.start()
        try await wait(until: { !self.waits.isEmpty })
        XCTAssertEqual(waits, [TimeInterval(5 * 3600)])
        XCTAssertEqual(tried, [])
    }

    /// A server that only failed is asked again after the interval, not whenever the app is
    /// opened (#153). It does not keep the other regions from being tried.
    func testOpeningTheAppDoesNotAskAFailingServerAgainAtOnce() async throws {
        try addRegion("First", pending: 50)
        try addRegion("Second", pending: 50, age: 1)
        waitsForEver = true
        let completer = makeCompleter { _ in try self.result(pending: 50, serverFailed: true) }
        completer.start()
        try await wait(until: { self.waits.count == 1 })
        XCTAssertEqual(tried, ["First", "Second"])

        clock += .seconds(300)
        completer.start()
        try await wait(until: { self.waits.count == 2 })
        XCTAssertEqual(waits, [RegionCompleter.retryInterval, RegionCompleter.retryInterval - 300])
        XCTAssertEqual(tried, ["First", "Second"])

        clock += .seconds(RegionCompleter.retryInterval - 300)
        completer.start()
        try await wait(until: { self.waits.count == 3 })
        XCTAssertEqual(tried, ["First", "Second", "First", "Second"])
    }

    /// A server that ended the requests by asking for a short pause is not asked sooner than one
    /// that failed (#161).
    func testOpeningTheAppDoesNotAskAServerAgainRightAfterAShortPause() async throws {
        try addRegion("Alps", pending: 50)
        waitsForEver = true
        let completer = makeCompleter { _ in try self.result(pending: 50, serverWait: 60) }
        completer.start()
        try await wait(until: { self.waits.count == 1 })

        clock += .seconds(300)
        completer.start()
        try await wait(until: { self.waits.count == 2 })
        XCTAssertEqual(waits, [RegionCompleter.retryInterval, RegionCompleter.retryInterval - 300])
        XCTAssertEqual(tried, ["Alps"])
    }

    /// A server that failed during a download the user started is not asked at once either,
    /// with or without a tile (#153). It counts from the failure, not from the end of the
    /// routing build that follows.
    func testAServerThatFailedDuringADownloadIsNotAskedAtOnceEither() async throws {
        try addRegion("Alps", pending: 5)
        waitsForEver = true
        let interval = RegionCompleter.retryInterval
        let afterDownload = makeCompleter { _ in try self.result(pending: 0) }
        let download = try result(pending: 5, serverFailed: true)
        afterDownload.tilesFetched(download)
        clock += .seconds(300)
        afterDownload.start()
        try await wait(until: { self.waits.count == 1 })
        afterDownload.downloadEnded(download)
        try await wait(until: { self.waits.count == 2 })
        afterDownload.start()
        try await wait(until: { self.waits.count == 3 })
        XCTAssertEqual(waits, [interval - 300, interval, interval - 300])

        let afterFailure = makeCompleter { _ in try self.result(pending: 0) }
        afterFailure.leaveServerAlone(for: 0, rest: true)
        afterFailure.start()
        try await wait(until: { self.waits.count == 4 })
        XCTAssertEqual(waits.last, interval)
        XCTAssertEqual(tried, [])
    }

    /// If the new file was put in place but could not be recorded, the next attempt finds
    /// nothing to add. The watch still needs the file.
    func testARegionWhoseLastTilesWereNotRecordedIsReported() async throws {
        try addRegion("Alps", pending: 5)
        makeCompleter {
            RegionTileDownload(
                fileURL: self.storage.mbtilesURL(for: $0), totalTiles: 10, storedTiles: 10, pendingTiles: 0,
                failure: nil, serverWait: 0
            )
        }.start()
        try await wait(until: { self.completed == ["Alps"] })
        XCTAssertEqual(storage.regions.first?.pendingTiles, 0)
    }

    /// Opening the app during an attempt does not start a second one.
    func testARunningAttemptIsLeftAlone() async throws {
        try addRegion("Alps", pending: 5)
        var goOn: CheckedContinuation<Void, Never>?
        let completer = makeCompleter { _ in
            await withCheckedContinuation { goOn = $0 }
            return try self.result(pending: 0)
        }
        completer.start()
        try await wait(until: { goOn != nil })
        completer.start()
        goOn?.resume()
        try await wait(until: { self.completed == ["Alps"] })
        XCTAssertEqual(tried, ["Alps"])
    }

    /// A region deleted during an attempt is neither listed again nor sent to the watch.
    func testARegionDeletedMeanwhileStaysDeleted() async throws {
        let region = try addRegion("Alps", pending: 5)
        var isDone = false
        makeCompleter { _ in
            defer { isDone = true }
            try self.storage.deleteRegion(region)
            return try self.result(pending: 0)
        }.start()
        try await wait(until: { isDone })
        try await Task.sleep(for: .milliseconds(50))
        XCTAssertEqual(storage.regions, [])
        XCTAssertEqual(completed, [])
        XCTAssertFalse(FileManager.default.fileExists(atPath: storage.mbtilesURL(for: region).path))
    }
}
