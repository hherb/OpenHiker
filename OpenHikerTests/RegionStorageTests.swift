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

/// Tests for ``RegionListFile`` and ``RegionStorage`` (#125): a region list that exists but
/// cannot be read must never be read as empty and then written over.
///
/// The tests are synchronous, so they run on the main thread, where ``RegionStorage``
/// publishes at once. An `async` test would read `regions` before the publish.
final class RegionStorageTests: XCTestCase {

    /// A fresh temporary folder per test, used as the Documents directory; removed in
    /// `tearDownWithError`.
    private var tempDir: URL!

    /// The region list file inside `tempDir`.
    private var listURL: URL { tempDir.appendingPathComponent(RegionListFile.fileName) }

    /// Bytes that are not a JSON array of regions.
    private let garbage = Data("{ not a region list".utf8)

    /// POSIX permissions of a folder whose entries cannot be added, replaced or removed.
    private let readOnlyFolder = 0o555

    /// POSIX permissions of a folder its owner can change again.
    private let writableFolder = 0o755

    /// How many threads change the list at once in the lock test.
    private let overlappingUpdates = 50

    /// Creates the temporary Documents directory.
    override func setUpWithError() throws {
        tempDir = FileManager.default.temporaryDirectory
            .appendingPathComponent("RegionStorageTests-\(UUID().uuidString)", isDirectory: true)
        try FileManager.default.createDirectory(at: tempDir, withIntermediateDirectories: true)
    }

    /// Removes the temporary Documents directory.
    override func tearDownWithError() throws {
        try? FileManager.default.removeItem(at: tempDir)
    }

    /// Builds a region. A larger `age` gives an older creation date.
    private func region(_ name: String, age: TimeInterval = 0) -> Region {
        Region(
            id: UUID(),
            name: name,
            boundingBox: BoundingBox(north: 47.1, south: 47, east: 11.1, west: 11),
            zoomLevels: 12...15,
            createdAt: Date(timeIntervalSince1970: 1_000_000 - age),
            tileCount: 10,
            fileSizeBytes: 1000,
            hasRoutingData: false
        )
    }

    /// Creates the region's MBTiles file in the store's `regions/` folder and returns its URL.
    private func makeMBTiles(for region: Region, in storage: RegionStorage) throws -> URL {
        let url = storage.mbtilesURL(for: region)
        try Data("tiles".utf8).write(to: url)
        return url
    }

    /// Sets the POSIX permissions of a folder.
    private func setPermissions(_ permissions: Int, of folder: URL) throws {
        try FileManager.default.setAttributes([.posixPermissions: permissions], ofItemAtPath: folder.path)
    }

    // MARK: - RegionListFile

    /// A list that was never written is an empty list, not an error.
    func testMissingFileReadsAsEmptyList() throws {
        let regions: [Region] = try RegionListFile.load(from: listURL)
        XCTAssertTrue(regions.isEmpty)
    }

    /// A file of nothing but whitespace, or of no bytes at all, holds no regions to lose.
    func testBlankFileReadsAsEmptyList() throws {
        for blank in [Data(" \n\t".utf8), Data()] {
            try blank.write(to: listURL)
            let regions: [Region] = try RegionListFile.load(from: listURL)
            XCTAssertTrue(regions.isEmpty)
        }
    }

    /// The bug of #125: a file that cannot be decoded was read as an empty list.
    func testUnreadableFileThrowsInsteadOfReadingAsEmpty() throws {
        try garbage.write(to: listURL)
        XCTAssertThrowsError(try RegionListFile.load(from: listURL) as [Region]) { error in
            guard case RegionListError.unreadable = error else {
                return XCTFail("Expected .unreadable, got \(error)")
            }
            XCTAssertTrue(error.localizedDescription.hasPrefix("Cannot read the list of downloaded regions"))
        }
    }

    /// A list that cannot be read at all (here: a folder in its place) is unreadable too.
    func testFolderInPlaceOfTheListIsUnreadable() throws {
        try FileManager.default.createDirectory(at: listURL, withIntermediateDirectories: false)
        XCTAssertThrowsError(try RegionListFile.load(from: listURL) as [Region]) { error in
            guard case RegionListError.unreadable = error else {
                return XCTFail("Expected .unreadable, got \(error)")
            }
        }
    }

    /// A change to an unreadable list is refused and the file keeps its bytes.
    func testUpdateLeavesAnUnreadableFileUntouched() throws {
        try garbage.write(to: listURL)
        let added = region("New")
        XCTAssertThrowsError(
            try RegionListFile.update(at: listURL) { (all: inout [Region]) in all.append(added) }
        ) { error in
            guard case RegionListError.unreadable = error else {
                return XCTFail("Expected .unreadable, got \(error)")
            }
        }
        XCTAssertEqual(try Data(contentsOf: listURL), garbage)
    }

    /// Each change starts from the stored list and is stored.
    func testUpdateWritesTheChangedList() throws {
        let first = region("First")
        let second = region("Second")
        try RegionListFile.update(at: listURL) { (all: inout [Region]) in all.append(first) }
        let written: [Region] = try RegionListFile.update(at: listURL) { all in all.append(second) }
        XCTAssertEqual(written.map(\.id), [first.id, second.id])
        let stored: [Region] = try RegionListFile.load(from: listURL)
        XCTAssertEqual(stored.map(\.id), [first.id, second.id])
    }

    /// Without the lock, two threads read the same list and one change is lost.
    func testOverlappingUpdatesAllEndUpInTheList() throws {
        let regions = (0..<overlappingUpdates).map { region("R\($0)") }
        DispatchQueue.concurrentPerform(iterations: regions.count) { index in
            // A failed update shows as a missing region in the assertion below
            _ = try? RegionListFile.update(at: listURL) { (all: inout [Region]) in all.append(regions[index]) }
        }
        let stored: [Region] = try RegionListFile.load(from: listURL)
        XCTAssertEqual(Set(stored.map(\.id)), Set(regions.map(\.id)))
    }

    /// A write that fails is reported as `.unwritable` and leaves the stored list as it was.
    func testUpdateThatCannotWriteThrowsUnwritableAndKeepsTheList() throws {
        try RegionListFile.update(at: listURL) { (all: inout [Region]) in all.append(self.region("Stored")) }
        let before = try Data(contentsOf: listURL)
        try setPermissions(readOnlyFolder, of: tempDir)
        defer { try? setPermissions(writableFolder, of: tempDir) }

        XCTAssertThrowsError(
            try RegionListFile.update(at: listURL) { (all: inout [Region]) in all.append(self.region("New")) }
        ) { error in
            guard case RegionListError.unwritable = error else {
                return XCTFail("Expected .unwritable, got \(error)")
            }
            XCTAssertTrue(error.localizedDescription.hasPrefix("Cannot save the list of downloaded regions"))
        }
        XCTAssertEqual(try Data(contentsOf: listURL), before)
    }

    /// The watch stores ``RegionMetadata`` in the same file, replacing a region by its id.
    func testRegionMetadataListReplacesARegionByItsId() throws {
        var metadata = RegionMetadata(from: region("Before"))
        try RegionListFile.update(at: listURL) { (all: inout [RegionMetadata]) in all.append(metadata) }
        metadata.name = "After"
        let written: [RegionMetadata] = try RegionListFile.update(at: listURL) { all in
            all.removeAll { $0.id == metadata.id }
            all.append(metadata)
        }
        XCTAssertEqual(written.map(\.name), ["After"])
    }

    /// A list in the format the released apps write must still be read. A new field that
    /// is not optional would make every stored list unreadable, and so block every change.
    func testListsInTheStoredFormatAreRead() throws {
        let id = "6F9619FF-8B86-D011-B42D-00C04FC964FF"
        let box = #"{"north":47.1,"south":47,"east":11.1,"west":11}"#

        let phoneList = #"[{"id":"\#(id)","name":"Stored","boundingBox":\#(box),"zoomLevels":[12,15],"#
            + #""createdAt":700000000,"tileCount":10,"fileSizeBytes":1000,"hasRoutingData":true}]"#
        try Data(phoneList.utf8).write(to: listURL)
        let regions: [Region] = try RegionListFile.load(from: listURL)
        XCTAssertEqual(regions.map(\.name), ["Stored"])
        XCTAssertEqual(regions.first?.zoomLevels, 12...15)

        let watchList = #"[{"id":"\#(id)","name":"Stored","boundingBox":\#(box),"minZoom":12,"maxZoom":15,"#
            + #""tileCount":10,"hasRoutingData":true}]"#
        try Data(watchList.utf8).write(to: listURL)
        let metadata: [RegionMetadata] = try RegionListFile.load(from: listURL)
        XCTAssertEqual(metadata.map(\.name), ["Stored"])
    }

    // MARK: - RegionStorage

    /// The list is published newest first and read back the same by a new instance.
    func testSavedRegionsAreListedNewestFirstAndSurviveAReload() throws {
        let storage = RegionStorage(documentsDirectory: tempDir)
        let old = region("Old", age: 100)
        let new = region("New")
        try storage.saveRegion(old)
        try storage.saveRegion(new)
        XCTAssertEqual(storage.regions.map(\.id), [new.id, old.id])

        let reloaded = RegionStorage(documentsDirectory: tempDir)
        XCTAssertEqual(reloaded.regions.map(\.id), [new.id, old.id])
        XCTAssertNil(reloaded.loadError)
    }

    /// An unreadable list is reported, with the reason, and no save writes over it.
    func testUnreadableListIsReportedAndNeverWrittenOver() throws {
        try garbage.write(to: listURL)
        let storage = RegionStorage(documentsDirectory: tempDir)
        XCTAssertEqual(storage.loadError?.hasPrefix("Cannot read the list of downloaded regions"), true)
        XCTAssertTrue(storage.regions.isEmpty)

        XCTAssertThrowsError(try storage.saveRegion(region("New")))
        XCTAssertThrowsError(try storage.loadRegionsOrThrow())
        XCTAssertEqual(try Data(contentsOf: listURL), garbage)
    }

    /// A list that turns unreadable after it was loaded: the loaded regions stay on show,
    /// and a delete or rename changes neither the file nor the region's map file.
    func testListThatBecomesUnreadableKeepsTheLoadedRegionsAndTheirFiles() throws {
        let storage = RegionStorage(documentsDirectory: tempDir)
        let saved = region("Saved")
        try storage.saveRegion(saved)
        let mbtiles = try makeMBTiles(for: saved, in: storage)
        try garbage.write(to: listURL)

        storage.loadRegions()
        XCTAssertNotNil(storage.loadError)
        XCTAssertEqual(storage.regions.map(\.id), [saved.id])

        XCTAssertThrowsError(try storage.deleteRegion(saved))
        XCTAssertThrowsError(try storage.renameRegion(saved, to: "Renamed"))
        XCTAssertTrue(FileManager.default.fileExists(atPath: mbtiles.path))
        XCTAssertEqual(try Data(contentsOf: listURL), garbage)
        XCTAssertEqual(storage.regions.map(\.name), ["Saved"])
    }

    /// A change that finds the list unreadable reports it, without a load before it.
    func testChangeThatFindsTheListUnreadableReportsIt() throws {
        let storage = RegionStorage(documentsDirectory: tempDir)
        XCTAssertNil(storage.loadError)
        try garbage.write(to: listURL)

        XCTAssertThrowsError(try storage.saveRegion(region("New")))
        XCTAssertNotNil(storage.loadError)
    }

    /// The error goes away with the next read that works.
    func testLoadErrorClearsOnceTheListReadsAgain() throws {
        try garbage.write(to: listURL)
        let storage = RegionStorage(documentsDirectory: tempDir)
        XCTAssertNotNil(storage.loadError)

        try FileManager.default.removeItem(at: listURL)
        storage.loadRegions()
        XCTAssertNil(storage.loadError)
    }

    /// A list that reads but cannot be written: the change throws, the stored list, the
    /// published regions and the map file stay, and it is not reported as a read error.
    func testFailedWriteKeepsTheListTheRegionsAndTheFiles() throws {
        let storage = RegionStorage(documentsDirectory: tempDir)
        let saved = region("Saved")
        try storage.saveRegion(saved)
        let mbtiles = try makeMBTiles(for: saved, in: storage)
        let before = try Data(contentsOf: listURL)
        try setPermissions(readOnlyFolder, of: tempDir)
        defer { try? setPermissions(writableFolder, of: tempDir) }

        XCTAssertThrowsError(try storage.saveRegion(region("New")))
        XCTAssertThrowsError(try storage.deleteRegion(saved))
        XCTAssertEqual(try Data(contentsOf: listURL), before)
        XCTAssertEqual(storage.regions.map(\.id), [saved.id])
        XCTAssertNil(storage.loadError)
        XCTAssertTrue(FileManager.default.fileExists(atPath: mbtiles.path))
    }

    /// A rename is read back by a new instance.
    func testRenameIsStored() throws {
        let storage = RegionStorage(documentsDirectory: tempDir)
        let saved = region("Before")
        try storage.saveRegion(saved)
        try storage.renameRegion(saved, to: "After")
        XCTAssertEqual(RegionStorage(documentsDirectory: tempDir).regions.map(\.name), ["After"])
    }

    /// A rename is given the copy of the region the alert opened with. Only its name may
    /// be stored, or a change made meanwhile (here: routing data) would be undone.
    func testRenameChangesOnlyTheNameOfTheStoredRegion() throws {
        let storage = RegionStorage(documentsDirectory: tempDir)
        let copyFromBefore = region("Before")
        try storage.saveRegion(copyFromBefore)
        XCTAssertNotNil(try storage.markRoutingDataBuilt(for: copyFromBefore.id))

        try storage.renameRegion(copyFromBefore, to: "After")

        XCTAssertEqual(storage.regions.map(\.name), ["After"])
        XCTAssertEqual(storage.regions.map(\.hasRoutingData), [true])
    }

    /// The routing flag is set on the stored region, so a rename made during the build
    /// stays, and a region deleted during the build is not listed again.
    func testMarkRoutingDataBuiltKeepsARenameAndSkipsADeletedRegion() throws {
        let storage = RegionStorage(documentsDirectory: tempDir)
        let renamed = region("Before")
        let deleted = region("Deleted", age: 100)
        try storage.saveRegion(renamed)
        try storage.saveRegion(deleted)
        try storage.renameRegion(renamed, to: "After")
        try storage.deleteRegion(deleted)

        let marked = try storage.markRoutingDataBuilt(for: renamed.id)
        XCTAssertEqual(marked?.name, "After")
        XCTAssertEqual(marked?.hasRoutingData, true)
        XCTAssertNil(try storage.markRoutingDataBuilt(for: deleted.id))
        XCTAssertEqual(RegionStorage(documentsDirectory: tempDir).regions.map(\.id), [renamed.id])
    }

    /// What the downloader returns for a region that now has 12 tiles and misses 3.
    private func completion(at file: URL) -> RegionTileDownload {
        RegionTileDownload(
            fileURL: file, totalTiles: 15, storedTiles: 12, pendingTiles: 3, failure: nil, serverWait: 0
        )
    }

    /// The completed file takes the place of the old one. A rename made meanwhile stays.
    func testCompletedTilesReplaceTheFileAndChangeOnlyTheCounts() throws {
        let storage = RegionStorage(documentsDirectory: tempDir)
        let listed = region("Before")
        try storage.saveRegion(listed)
        let file = try makeMBTiles(for: listed, in: storage)
        let copy = tempDir.appendingPathComponent("copy.mbtiles")
        try Data("more tiles".utf8).write(to: copy)
        try storage.renameRegion(listed, to: "After")

        let saved = try storage.saveCompletedTiles(completion(at: copy), for: listed.id)

        XCTAssertEqual(try Data(contentsOf: file), Data("more tiles".utf8))
        XCTAssertFalse(FileManager.default.fileExists(atPath: copy.path))
        let stored = try XCTUnwrap(RegionStorage(documentsDirectory: tempDir).regions.first)
        XCTAssertEqual(stored, saved)
        XCTAssertEqual(stored.name, "After")
        XCTAssertEqual(stored.tileCount, 12)
        XCTAssertEqual(stored.tilesToFetch, 3)
        XCTAssertEqual(stored.fileSizeBytes, 10)
        XCTAssertEqual(try storage.markRoutingDataBuilt(for: listed.id)?.pendingTiles, 3)
    }

    /// A region deleted while its tiles were fetched stays deleted.
    func testCompletedTilesOfADeletedRegionAreDiscarded() throws {
        let storage = RegionStorage(documentsDirectory: tempDir)
        let deleted = region("Deleted")
        let copy = tempDir.appendingPathComponent("copy.mbtiles")
        try Data("more tiles".utf8).write(to: copy)

        XCTAssertNil(try storage.saveCompletedTiles(completion(at: copy), for: deleted.id))
        XCTAssertFalse(FileManager.default.fileExists(atPath: copy.path))
        XCTAssertFalse(FileManager.default.fileExists(atPath: storage.mbtilesURL(for: deleted).path))
    }

    /// A list written before the app kept the number of pending tiles is still readable. The
    /// number shown is then estimated from the region's size.
    func testAListWithoutPendingTilesIsReadAndEstimated() throws {
        let old = region("Old")
        let data = try JSONEncoder().encode([old])
        XCTAssertFalse(try XCTUnwrap(String(data: data, encoding: .utf8)).contains("pendingTiles"))
        let read = try XCTUnwrap(JSONDecoder().decode([Region].self, from: data).first)

        XCTAssertNil(read.pendingTiles)
        let expected = read.boundingBox.estimateTileCount(zoomLevels: read.zoomLevels)
        XCTAssertGreaterThan(expected, 10)
        XCTAssertEqual(read.tilesToFetch, expected - 10)
    }

    /// The region lists say how many tiles are missing and whether the app tries to get them.
    /// They say nothing about a region that has them all.
    func testTheMissingTilesNote() {
        var listed = region("Listed")
        let total = listed.boundingBox.estimateTileCount(zoomLevels: listed.zoomLevels)
        listed.pendingTiles = 0
        listed.tileCount = total
        XCTAssertNil(listed.missingTilesNote)
        listed.tileCount = total - 1
        XCTAssertEqual(listed.missingTilesNote, "1 map tile is missing and cannot be downloaded.")
        listed.tileCount = total - 2
        XCTAssertEqual(listed.missingTilesNote, "2 map tiles are missing and cannot be downloaded.")
        listed.pendingTiles = 1
        XCTAssertEqual(
            listed.missingTilesNote, "1 map tile is missing. OpenHiker keeps trying to get it while it is open."
        )
        listed.pendingTiles = 7
        XCTAssertEqual(
            listed.missingTilesNote, "7 map tiles are missing. OpenHiker keeps trying to get them while it is open."
        )
        XCTAssertEqual(
            listed.missingTilesNote(cause: "The server is busy."),
            "7 map tiles are missing. The server is busy. OpenHiker keeps trying to get them while it is open."
        )
        listed.pendingTiles = 1
        XCTAssertEqual(
            listed.missingTilesNote(cause: "The server is busy."),
            "1 map tile is missing. The server is busy. OpenHiker keeps trying to get it while it is open."
        )
        listed.pendingTiles = 0
        XCTAssertEqual(
            listed.missingTilesNote(cause: "The server is busy."), "2 map tiles are missing and cannot be downloaded."
        )
        listed.tileCount = total
        XCTAssertNil(listed.missingTilesNote(cause: "The server is busy."))
    }

    /// A region that is saved again loses its entry in the completion problems. The entry
    /// counts the tiles of the region as it was, and another device may send a complete copy,
    /// which is never completed again.
    func testSavingARegionAgainEndsItsCompletionProblem() throws {
        let storage = RegionStorage(documentsDirectory: tempDir)
        var received = region("Received")
        let other = region("Other", age: 100)
        try storage.saveRegion(received)
        try storage.saveRegion(other)
        storage.completionProblems = [received.id: "7 map tiles are missing.", other.id: "The storage is full."]

        received.pendingTiles = 0
        try storage.saveRegion(received)
        XCTAssertEqual(storage.completionProblems, [other.id: "The storage is full."])
    }

    /// A delete removes the region's map file and routing database, and no other region's.
    func testDeleteRemovesTheRegionAndItsFiles() throws {
        let storage = RegionStorage(documentsDirectory: tempDir)
        let kept = region("Kept", age: 100)
        let deleted = region("Deleted")
        try storage.saveRegion(kept)
        try storage.saveRegion(deleted)
        let keptFile = try makeMBTiles(for: kept, in: storage)
        let deletedFile = try makeMBTiles(for: deleted, in: storage)
        let deletedRouting = storage.routingDbURL(for: deleted)
        try Data("routing".utf8).write(to: deletedRouting)

        try storage.deleteRegion(deleted)

        XCTAssertEqual(RegionStorage(documentsDirectory: tempDir).regions.map(\.id), [kept.id])
        XCTAssertFalse(FileManager.default.fileExists(atPath: deletedFile.path))
        XCTAssertFalse(FileManager.default.fileExists(atPath: deletedRouting.path))
        XCTAssertTrue(FileManager.default.fileExists(atPath: keptFile.path))
    }

    /// When the files cannot be deleted, the regions are off the list all the same, the
    /// error says so, and one such failure does not stop the delete of the next region.
    func testDeleteThatCannotRemoveTheFilesSaysTheRegionIsOffTheList() throws {
        let storage = RegionStorage(documentsDirectory: tempDir)
        let regions = [region("A"), region("B", age: 100), region("C", age: 200)]
        for region in regions {
            try storage.saveRegion(region)
            _ = try makeMBTiles(for: region, in: storage)
        }
        let regionsFolder = storage.mbtilesURL(for: regions[0]).deletingLastPathComponent()
        try setPermissions(readOnlyFolder, of: regionsFolder)
        defer { try? setPermissions(writableFolder, of: regionsFolder) }

        XCTAssertThrowsError(try storage.deleteRegions(at: IndexSet([0, 1]))) { error in
            guard case RegionDeleteError.filesNotDeleted(let name, _) = error else {
                return XCTFail("Expected .filesNotDeleted, got \(error)")
            }
            XCTAssertEqual(name, "A")
            XCTAssertTrue(error.localizedDescription.contains("removed from the list"))
        }
        XCTAssertEqual(RegionStorage(documentsDirectory: tempDir).regions.map(\.name), ["C"])
    }

    /// Each delete shifts the list, so the offsets must be resolved before the first one.
    func testDeleteAtOffsetsDeletesTheRegionsAtThoseOffsets() throws {
        let storage = RegionStorage(documentsDirectory: tempDir)
        let regions = [region("A"), region("B", age: 100), region("C", age: 200)]
        for region in regions {
            try storage.saveRegion(region)
        }
        XCTAssertEqual(storage.regions.map(\.name), ["A", "B", "C"])

        try storage.deleteRegions(at: IndexSet([0, 1]))

        XCTAssertEqual(storage.regions.map(\.name), ["C"])
    }

    // MARK: - Saving a downloaded region (#140)

    /// Creates the map file and the routing database of a region whose download just ended.
    private func makeDownloadedFiles(for region: Region, in storage: RegionStorage) throws -> [URL] {
        let routing = storage.routingDbURL(for: region)
        try Data("graph".utf8).write(to: routing)
        return [try makeMBTiles(for: region, in: storage), routing]
    }

    /// Whether any of the files is still on disk.
    private func anyExists(_ files: [URL]) -> Bool {
        files.contains { FileManager.default.fileExists(atPath: $0.path) }
    }

    /// A downloaded region that is added to the list keeps its files.
    func testDownloadedRegionIsListedAndKeepsItsFiles() throws {
        let storage = RegionStorage(documentsDirectory: tempDir)
        let downloaded = region("Downloaded")
        let files = try makeDownloadedFiles(for: downloaded, in: storage)

        try storage.saveDownloadedRegion(downloaded)

        XCTAssertEqual(storage.regions.map(\.id), [downloaded.id])
        XCTAssertTrue(files.allSatisfy { FileManager.default.fileExists(atPath: $0.path) })
    }

    /// A downloaded region that cannot be added to the list loses its files: nothing would
    /// list them, so the app could never delete them.
    func testDownloadedRegionThatCannotBeListedLosesItsFiles() throws {
        let storage = RegionStorage(documentsDirectory: tempDir)
        let downloaded = region("Downloaded")
        let files = try makeDownloadedFiles(for: downloaded, in: storage)
        try garbage.write(to: listURL)

        XCTAssertThrowsError(try storage.saveDownloadedRegion(downloaded)) { error in
            guard case RegionListError.unreadable = error else {
                return XCTFail("Expected .unreadable, got \(error)")
            }
        }

        XCTAssertFalse(anyExists(files))
        XCTAssertEqual(try Data(contentsOf: listURL), garbage)
    }

    /// A download that was cancelled before its region was listed is not listed, and loses
    /// its files. On the main actor, so the task below starts only after its cancel.
    @MainActor
    func testCancelledDownloadIsNotListedAndLosesItsFiles() async throws {
        let storage = RegionStorage(documentsDirectory: tempDir)
        let downloaded = region("Downloaded")
        let files = try makeDownloadedFiles(for: downloaded, in: storage)

        let save = Task { @MainActor in try storage.saveDownloadedRegion(downloaded) }
        save.cancel()
        let result = await save.result

        XCTAssertThrowsError(try result.get()) { XCTAssertTrue($0 is CancellationError) }
        XCTAssertFalse(anyExists(files))
        XCTAssertTrue(storage.regions.isEmpty)
        XCTAssertFalse(FileManager.default.fileExists(atPath: listURL.path))
    }
}
