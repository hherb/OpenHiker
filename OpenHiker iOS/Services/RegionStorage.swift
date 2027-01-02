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

/// Why a region's files could not be deleted. The message is shown to the user as it is.
enum RegionDeleteError: LocalizedError {
    /// The region is off the list, but one of its files could not be deleted. The values
    /// are the region's name and the reason.
    case filesNotDeleted(regionName: String, reason: String)

    /// The message shown to the user: what was done, what was not, and the reason.
    var errorDescription: String? {
        switch self {
        case .filesNotDeleted(let regionName, let reason):
            return "\"\(regionName)\" was removed from the list, but its map files could not be deleted: \(reason)"
        }
    }
}

/// Manages persistent storage of downloaded map regions on iOS and macOS.
///
/// It handles saving, loading, and deleting ``Region`` objects and their associated
/// MBTiles database files. Region metadata is persisted as a JSON array in the app's
/// Documents directory, while tile data is stored as individual `.mbtiles` files in a
/// `regions/` subdirectory. The app uses ``shared``; tests create their own instance.
///
/// ## Storage layout
/// ```
/// Documents/
///   regions_metadata.json       ← JSON array of Region objects
///   regions/
///     <uuid>.mbtiles            ← SQLite MBTiles databases (one per region)
///     <uuid>.routing.db         ← routing graph (only for regions with routing data)
/// ```
class RegionStorage: ObservableObject {
    /// Shared singleton instance used throughout the iOS and macOS apps.
    static let shared = RegionStorage(
        documentsDirectory: FileManager.default.urls(for: .documentDirectory, in: .userDomainMask).first!
    )

    /// All currently saved regions, sorted by creation date (newest first).
    @Published private(set) var regions: [Region] = []

    /// Why the region list could not be read (#125). Set by the last read that failed;
    /// cleared by the next read or change that reads the list.
    ///
    /// While the file stays unreadable, ``regions`` may be out of date and every change
    /// throws, because each change reads the file again first. That is why an unreadable
    /// list is never written over. The region lists show it.
    @Published private(set) var loadError: String?

    /// Why the last attempt did not complete a region, by region id: a problem on this device,
    /// such as a full disk (#150), or ``Region/missingTilesNote(cause:)`` with what the server
    /// or the network did (#162), or that a server's pause keeps it from being tried (#166). The
    /// region lists show it in place of ``Region/missingTilesNote``. ``RegionCompleter`` sets it
    /// at every attempt and when a pause begins; it is not stored, because a full disk could not
    /// take it and the app tries again when it is opened.
    @Published var completionProblems: [UUID: String] = [:]

    private let fileManager = FileManager.default

    /// The directory that holds the metadata file and the `regions/` subdirectory.
    private let documentsDirectory: URL

    /// The subdirectory where MBTiles database files are stored.
    private var regionsDirectory: URL {
        documentsDirectory.appendingPathComponent("regions", isDirectory: true)
    }

    /// Full URL to the JSON metadata file.
    private var metadataURL: URL {
        documentsDirectory.appendingPathComponent(RegionListFile.fileName)
    }

    /// Runs `work` on the main thread, at once when already there. The published
    /// properties change only here, to avoid SwiftUI's "Publishing changes from
    /// background threads" warnings.
    ///
    /// Off the main thread the work is queued, so ``regions`` and ``loadError`` are not
    /// yet updated when the caller returns.
    ///
    /// - Parameter work: The change to the published properties.
    private func onMain(_ work: @escaping () -> Void) {
        if Thread.isMainThread {
            work()
        } else {
            DispatchQueue.main.async(execute: work)
        }
    }

    /// Publishes a list that was read or written successfully, newest region first, and
    /// clears ``loadError``.
    ///
    /// - Parameter list: The regions as stored, in any order.
    private func publish(_ list: [Region]) {
        let sorted = list.sorted { $0.createdAt > $1.createdAt }
        onMain {
            self.regions = sorted
            self.loadError = nil
        }
    }

    /// Creates the regions directory if needed and loads existing region metadata.
    ///
    /// The app uses ``shared``, on its Documents directory. Tests pass a temporary one.
    ///
    /// - Parameter documentsDirectory: Where the metadata file and `regions/` live.
    init(documentsDirectory: URL) {
        self.documentsDirectory = documentsDirectory
        ensureDirectoriesExist()
        loadRegions()
    }

    /// Creates the `regions/` subdirectory if it doesn't already exist.
    private func ensureDirectoriesExist() {
        try? fileManager.createDirectory(at: regionsDirectory, withIntermediateDirectories: true)
    }

    // MARK: - Public Methods

    /// Loads all saved regions from the JSON metadata file on disk.
    ///
    /// Populates the ``regions`` array sorted by creation date (newest first). A missing
    /// file gives an empty list. A file that cannot be read leaves ``regions`` as it was
    /// and sets ``loadError``.
    func loadRegions() {
        // The failure is logged and published in loadError by loadRegionsOrThrow
        try? loadRegionsOrThrow()
    }

    /// Loads the regions as ``loadRegions()`` does, and throws when the list cannot be read.
    ///
    /// A download calls this first, so it fails before fetching tiles for a region it
    /// could not add to the list.
    ///
    /// - Throws: ``RegionListError/unreadable(_:)``, also published in ``loadError``.
    func loadRegionsOrThrow() throws {
        do {
            publish(try RegionListFile.load(from: metadataURL))
        } catch {
            onMain { self.loadError = error.localizedDescription }
            throw error
        }
    }

    /// Reads the stored list, applies `change`, writes it and publishes the result.
    ///
    /// The list is read from disk each time, not taken from ``regions``, so a list that
    /// cannot be read is never replaced by what is in memory.
    ///
    /// - Parameter change: Edits the stored regions in place.
    /// - Throws: ``RegionListError``. The file and ``regions`` are then unchanged.
    private func updateList(_ change: (inout [Region]) -> Void) throws {
        do {
            publish(try RegionListFile.update(at: metadataURL, change))
        } catch {
            if case RegionListError.unreadable = error {
                onMain { self.loadError = error.localizedDescription }
            } else {
                // A write that failed came after a read that worked, so the list is readable
                onMain { self.loadError = nil }
            }
            throw error
        }
    }

    /// Saves a new or updated region to persistent storage.
    ///
    /// If a region with the same ID already exists, it is replaced. The updated
    /// list is written to the JSON metadata file and the ``regions`` property is refreshed.
    /// The region's entry in ``completionProblems`` ends: it tells about the region as it
    /// was, and a complete copy from another device is never completed again.
    ///
    /// - Parameter region: The ``Region`` to save.
    /// - Throws: ``RegionListError`` when the stored list cannot be read or the new one
    ///   cannot be written. The stored list is then unchanged.
    func saveRegion(_ region: Region) throws {
        try updateList { all in
            all.removeAll { $0.id == region.id }
            all.append(region)
        }
        onMain { self.completionProblems[region.id] = nil }
    }

    /// Adds a region whose download just ended to the list, or deletes its files (#140).
    ///
    /// Every download ends with this step. A region that is not on the list cannot be
    /// deleted in the app, so its map file and routing database must not stay behind
    /// when the save fails (a full disk after a large download is the likely case).
    ///
    /// The step also checks whether the download's task was cancelled, because the
    /// routing build before it swallows a cancel. Call it on the main actor from a
    /// download the user can cancel: the cancel button runs there too, so a cancel
    /// comes either before this step, and nothing is saved, or after it.
    ///
    /// - Parameter region: The downloaded region; its files are already in `regions/`.
    /// - Throws: `CancellationError`, or as ``saveRegion(_:)``. The region is then not on
    ///   the list and its files are deleted. A file that cannot be deleted is only
    ///   logged: the error thrown is the reason the region was not saved.
    func saveDownloadedRegion(_ region: Region) throws {
        do {
            try Task.checkCancellation()
            try saveRegion(region)
        } catch {
            _ = deleteFiles(of: region)
            throw error
        }
    }

    /// Renames a region and persists the change to disk.
    ///
    /// Only the name of the stored region changes: `region` may be an older copy (the one
    /// the rename alert opened with), and saving all of it would undo a change made since.
    /// A region that is no longer on the list is left alone. The caller should also trigger
    /// ``WatchConnectivityManager/sendAvailableRegions()`` to push the updated name to the
    /// watch.
    ///
    /// - Parameters:
    ///   - region: The region to rename.
    ///   - newName: The new name for the region.
    /// - Throws: As ``saveRegion(_:)``.
    func renameRegion(_ region: Region, to newName: String) throws {
        try updateList { all in
            guard let index = all.firstIndex(where: { $0.id == region.id }) else { return }
            all[index].name = newName
        }
    }

    /// Marks a listed region as having routing data.
    ///
    /// Only that flag changes on the stored region. A routing build takes minutes, and
    /// the copy of the region it started with may be out of date by the end: saving that
    /// copy would undo a rename, or list a deleted region again without its map file.
    ///
    /// - Parameter regionId: The region whose routing database was built.
    /// - Returns: The stored region with the flag set, or `nil` when the region is no
    ///   longer on the list.
    /// - Throws: As ``saveRegion(_:)``.
    func markRoutingDataBuilt(for regionId: UUID) throws -> Region? {
        var marked: Region?
        try updateList { all in
            guard let index = all.firstIndex(where: { $0.id == regionId }) else { return }
            all[index].hasRoutingData = true
            marked = all[index]
        }
        return marked
    }

    /// Puts the file of a completed region in place of the one it was made from, and records
    /// the new tile counts.
    ///
    /// The file is replaced in one step, so nothing sees it half written. A map that has the
    /// old one open opens the new one at the next tile (``TileStore/getTile(_:)``). Only the
    /// counts and the file size change on the stored region. Call it on the main actor, where
    /// the views delete regions.
    ///
    /// - Parameters:
    ///   - download: What ``TileDownloader/completeRegion(_:fileURL:)`` returned.
    ///   - regionId: The region that was completed.
    /// - Returns: The stored region with the new counts, or `nil` when the region is no
    ///   longer on the list. The new file is then deleted.
    /// - Throws: As ``saveRegion(_:)``, or the error of the file system.
    func saveCompletedTiles(_ download: RegionTileDownload, for regionId: UUID) throws -> Region? {
        let listed: [Region] = try RegionListFile.load(from: metadataURL)
        guard let region = listed.first(where: { $0.id == regionId }) else {
            // Without new tiles this is the region's own file, which is deleted already
            if fileManager.fileExists(atPath: download.fileURL.path) {
                try fileManager.removeItem(at: download.fileURL)
            }
            return nil
        }
        let fileURL = mbtilesURL(for: region)
        if download.fileURL != fileURL {
            _ = try fileManager.replaceItemAt(fileURL, withItemAt: download.fileURL)
        }
        var saved: Region?
        try updateList { all in
            guard let index = all.firstIndex(where: { $0.id == regionId }) else { return }
            all[index].tileCount = download.storedTiles
            all[index].pendingTiles = download.pendingTiles
            all[index].fileSizeBytes = fileSize(at: fileURL)
            saved = all[index]
        }
        return saved
    }

    /// Deletes a region and its associated MBTiles and routing files from disk.
    ///
    /// The region is taken off the list first. If that fails, the files are kept: a
    /// listed region without its map would be worse than a file that nothing lists.
    ///
    /// - Parameter region: The ``Region`` to delete.
    /// - Throws: As ``saveRegion(_:)``; the region's files are then kept. Or
    ///   ``RegionDeleteError/filesNotDeleted(regionName:reason:)`` when the region is off
    ///   the list but a file could not be deleted.
    func deleteRegion(_ region: Region) throws {
        try updateList { all in
            all.removeAll { $0.id == region.id }
        }

        if let failure = deleteFiles(of: region) {
            throw RegionDeleteError.filesNotDeleted(
                regionName: region.name,
                reason: failure.localizedDescription
            )
        }
    }

    /// Deletes a region's map file and routing database, and logs each failure.
    ///
    /// - Parameter region: The region whose files are deleted. It need not be on the list.
    /// - Returns: The first failure, or `nil` when no file is left.
    private func deleteFiles(of region: Region) -> Error? {
        let files = [
            regionsDirectory.appendingPathComponent(region.mbtilesFilename),
            regionsDirectory.appendingPathComponent(region.routingDbFilename)
        ]
        // A file that is not there needs no deleting: the routing database is optional
        // and the map file may already be gone.
        var firstFailure: Error?
        for url in files where fileManager.fileExists(atPath: url.path) {
            do {
                try fileManager.removeItem(at: url)
            } catch {
                print("Error deleting \(url.lastPathComponent): \(error.localizedDescription)")
                firstFailure = firstFailure ?? error
            }
        }
        return firstFailure
    }

    /// Deletes regions at the specified index offsets from the ``regions`` array.
    ///
    /// Convenience method for SwiftUI's `onDelete` modifier.
    ///
    /// - Parameter offsets: The index set of regions to delete.
    /// - Throws: As ``deleteRegion(_:)``. A list that cannot be changed stops at once. A
    ///   region whose files could not be deleted does not stop the others; the first such
    ///   failure is thrown at the end.
    func deleteRegions(at offsets: IndexSet) throws {
        var firstFileFailure: RegionDeleteError?
        // Taken before the first delete: each delete shifts the indices of `regions`.
        for region in offsets.map({ regions[$0] }) {
            do {
                try deleteRegion(region)
            } catch let error as RegionDeleteError {
                firstFileFailure = firstFileFailure ?? error
            }
        }
        if let firstFileFailure { throw firstFileFailure }
    }

    /// Returns the file URL for a region's MBTiles database.
    ///
    /// - Parameter region: The ``Region`` whose MBTiles file URL is needed.
    /// - Returns: The full file URL to the `.mbtiles` file in the `regions/` directory.
    func mbtilesURL(for region: Region) -> URL {
        regionsDirectory.appendingPathComponent(region.mbtilesFilename)
    }

    /// Returns the file URL for a region's routing graph database.
    ///
    /// - Parameter region: The ``Region`` whose routing database file URL is needed.
    /// - Returns: The full file URL to the `.routing.db` file in the `regions/` directory.
    func routingDbURL(for region: Region) -> URL {
        regionsDirectory.appendingPathComponent(region.routingDbFilename)
    }

    /// Creates a ``Region`` object from a completed download.
    ///
    /// Extracts the file size from the downloaded MBTiles file and constructs a
    /// ``Region`` with the metadata from the original download request.
    ///
    /// - Parameters:
    ///   - request: The original ``RegionSelectionRequest`` that initiated the download.
    ///   - download: The finished download.
    ///   - hasRoutingData: Whether a routing database was built for the region.
    /// - Returns: A fully populated ``Region`` ready to be saved.
    func createRegion(
        from request: RegionSelectionRequest,
        download: RegionTileDownload,
        hasRoutingData: Bool = false
    ) -> Region {
        Region(
            id: UUID(uuidString: download.fileURL.deletingPathExtension().lastPathComponent) ?? UUID(),
            name: request.name,
            boundingBox: request.boundingBox,
            zoomLevels: request.zoomLevels,
            tileCount: download.storedTiles,
            fileSizeBytes: fileSize(at: download.fileURL),
            hasRoutingData: hasRoutingData,
            pendingTiles: download.pendingTiles
        )
    }

    /// The size of a file in bytes, or 0 if it cannot be read.
    private func fileSize(at url: URL) -> Int64 {
        (try? fileManager.attributesOfItem(atPath: url.path)[.size] as? Int64) ?? 0
    }

    /// Converts a ``Region`` to a ``RegionMetadata`` object for watch transfer.
    ///
    /// ``RegionMetadata`` is a lightweight representation used when sending region
    /// information to the Apple Watch via WatchConnectivity.
    ///
    /// - Parameter region: The ``Region`` to convert.
    /// - Returns: A ``RegionMetadata`` suitable for watch transfer.
    func metadata(for region: Region) -> RegionMetadata {
        RegionMetadata(from: region)
    }
}
