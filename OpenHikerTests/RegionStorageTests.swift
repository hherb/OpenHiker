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
final class RegionStorageTests: XCTestCase {

    /// A fresh temporary folder per test, used as the Documents directory; removed in `tearDown`.
    private var tempDir: URL!

    /// The region list file inside `tempDir`.
    private var listURL: URL { tempDir.appendingPathComponent(RegionListFile.fileName) }

    /// Bytes that are not a JSON array of regions.
    private let garbage = Data("{ not a region list".utf8)

    override func setUpWithError() throws {
        tempDir = FileManager.default.temporaryDirectory
            .appendingPathComponent("RegionStorageTests-\(UUID().uuidString)", isDirectory: true)
        try FileManager.default.createDirectory(at: tempDir, withIntermediateDirectories: true)
    }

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

    // MARK: - RegionListFile

    func testMissingFileReadsAsEmptyList() throws {
        let regions: [Region] = try RegionListFile.load(from: listURL)
        XCTAssertTrue(regions.isEmpty)
    }

    func testBlankFileReadsAsEmptyList() throws {
        try Data(" \n\t".utf8).write(to: listURL)
        let regions: [Region] = try RegionListFile.load(from: listURL)
        XCTAssertTrue(regions.isEmpty)
    }

    func testUnreadableFileThrowsInsteadOfReadingAsEmpty() throws {
        try garbage.write(to: listURL)
        XCTAssertThrowsError(try RegionListFile.load(from: listURL) as [Region]) { error in
            guard case RegionListError.unreadable = error else {
                return XCTFail("Expected .unreadable, got \(error)")
            }
        }
    }

    func testUpdateLeavesAnUnreadableFileUntouched() throws {
        try garbage.write(to: listURL)
        let added = region("New")
        XCTAssertThrowsError(try RegionListFile.update(at: listURL) { (all: inout [Region]) in all.append(added) })
        XCTAssertEqual(try Data(contentsOf: listURL), garbage)
    }

    func testUpdateWritesTheChangedList() throws {
        let first = region("First")
        let second = region("Second")
        try RegionListFile.update(at: listURL) { (all: inout [Region]) in all.append(first) }
        let written: [Region] = try RegionListFile.update(at: listURL) { all in all.append(second) }
        XCTAssertEqual(written.map(\.id), [first.id, second.id])
        let stored: [Region] = try RegionListFile.load(from: listURL)
        XCTAssertEqual(stored.map(\.id), [first.id, second.id])
    }

    // MARK: - RegionStorage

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

    func testUnreadableListIsReportedAndNeverWrittenOver() throws {
        try garbage.write(to: listURL)
        let storage = RegionStorage(documentsDirectory: tempDir)
        XCTAssertNotNil(storage.loadError)
        XCTAssertTrue(storage.regions.isEmpty)

        XCTAssertThrowsError(try storage.saveRegion(region("New")))
        XCTAssertThrowsError(try storage.loadRegionsOrThrow())
        XCTAssertEqual(try Data(contentsOf: listURL), garbage)
    }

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
    }

    func testLoadErrorClearsOnceTheListReadsAgain() throws {
        try garbage.write(to: listURL)
        let storage = RegionStorage(documentsDirectory: tempDir)
        XCTAssertNotNil(storage.loadError)

        try FileManager.default.removeItem(at: listURL)
        storage.loadRegions()
        XCTAssertNil(storage.loadError)
    }

    func testRenameIsStored() throws {
        let storage = RegionStorage(documentsDirectory: tempDir)
        let saved = region("Before")
        try storage.saveRegion(saved)
        try storage.renameRegion(saved, to: "After")
        XCTAssertEqual(RegionStorage(documentsDirectory: tempDir).regions.map(\.name), ["After"])
    }

    func testDeleteRemovesTheRegionAndItsFiles() throws {
        let storage = RegionStorage(documentsDirectory: tempDir)
        let kept = region("Kept", age: 100)
        let deleted = region("Deleted")
        try storage.saveRegion(kept)
        try storage.saveRegion(deleted)
        let keptFile = try makeMBTiles(for: kept, in: storage)
        let deletedFile = try makeMBTiles(for: deleted, in: storage)

        try storage.deleteRegion(deleted)

        XCTAssertEqual(RegionStorage(documentsDirectory: tempDir).regions.map(\.id), [kept.id])
        XCTAssertFalse(FileManager.default.fileExists(atPath: deletedFile.path))
        XCTAssertTrue(FileManager.default.fileExists(atPath: keptFile.path))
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
}
