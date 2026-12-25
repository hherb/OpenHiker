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

/// Tests for the receiving side of ``PeerTransferService``: a transfer in which a resource
/// failed must end as failed. The sender does not know and still sends the rest and `done:`.
///
/// No peer is involved: the tests hand resources to `handleReceivedResource` as the
/// session delegate would. The failures used here happen before anything is stored.
final class PeerTransferServiceTests: XCTestCase {

    /// A fresh temporary folder per test for the received files; removed in `tearDownWithError`.
    private var tempDir: URL!

    /// Creates the temporary folder.
    override func setUpWithError() throws {
        tempDir = FileManager.default.temporaryDirectory
            .appendingPathComponent("PeerTransferServiceTests-\(UUID().uuidString)", isDirectory: true)
        try FileManager.default.createDirectory(at: tempDir, withIntermediateDirectories: true)
    }

    /// Removes the temporary folder.
    override func tearDownWithError() throws {
        try? FileManager.default.removeItem(at: tempDir)
    }

    /// Writes a received resource to a temporary file, as MultipeerConnectivity does.
    private func receivedFile(_ contents: Data = Data()) throws -> URL {
        let url = tempDir.appendingPathComponent(UUID().uuidString)
        try contents.write(to: url)
        return url
    }

    /// Makes the service fail a transfer: a map file arrives with no manifest before it.
    private func failATransfer(_ service: PeerTransferService) throws {
        service.handleReceivedResource(name: "mbtiles:\(UUID().uuidString)", at: try receivedFile())
    }

    /// The bug: `done:` set the state to completed whatever had happened before it.
    func testFailedReceiveStaysFailedWhenTheSenderFinishes() throws {
        let service = PeerTransferService()
        try failATransfer(service)
        let failed = PeerTransferService.TransferState.failed("Received MBTiles without matching manifest")
        XCTAssertEqual(service.transferState, failed)

        service.handleReceivedResource(name: "waypoints:\(UUID().uuidString)", at: try receivedFile())
        XCTAssertEqual(service.transferState, failed)
        service.handleReceivedResource(name: "done:\(UUID().uuidString)", at: try receivedFile())
        XCTAssertEqual(service.transferState, failed)
    }

    /// A manifest starts a new transfer, which is not failed by the one before it.
    func testNextTransferIsNotFailedByTheOneBefore() throws {
        let service = PeerTransferService()
        try failATransfer(service)

        let region = Region(
            id: UUID(),
            name: "Sent",
            boundingBox: BoundingBox(north: 47.1, south: 47, east: 11.1, west: 11),
            zoomLevels: 12...15,
            createdAt: Date(timeIntervalSince1970: 1_000_000),
            tileCount: 10,
            fileSizeBytes: 1000,
            hasRoutingData: false
        )
        let manifest = try receivedFile(try JSONEncoder().encode(region))
        service.handleReceivedResource(name: "manifest:\(region.id.uuidString)", at: manifest)
        service.handleReceivedResource(name: "done:\(region.id.uuidString)", at: try receivedFile())

        XCTAssertEqual(service.transferState, .completed)
    }
}
