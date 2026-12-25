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

/// Manages persistent storage of downloaded map regions on iOS.
///
/// This singleton handles saving, loading, and deleting ``Region`` objects and their
/// associated MBTiles database files. Region metadata is persisted as a JSON array
/// in the app's Documents directory, while tile data is stored as individual `.mbtiles`
/// files in a `regions/` subdirectory.
///
/// ## Storage layout
/// ```
/// Documents/
///   regions_metadata.json       ← JSON array of Region objects
///   regions/
///     <uuid>.mbtiles            ← SQLite MBTiles databases (one per region)
/// ```
class RegionStorage: ObservableObject {
    /// Shared singleton instance used throughout the iOS app.
    static let shared = RegionStorage()

    /// All currently saved regions, sorted by creation date (newest first).
    @Published var regions: [Region] = []

    /// Why the region list could not be read; `nil` when the last read worked (#125).
    ///
    /// While it is set, ``regions`` may be out of date and every change throws, so the
    /// unreadable list is never written over. The region lists show it.
    @Published private(set) var loadError: String?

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
    private func onMain(_ work: @escaping () -> Void) {
        if Thread.isMainThread {
            work()
        } else {
            DispatchQueue.main.async(execute: work)
        }
    }

    /// Publishes a list that was read or written successfully, newest region first.
    private func publish(_ list: [Region]) {
        let sorted = list.sorted { $0.createdAt > $1.createdAt }
        onMain {
            self.regions = sorted
            self.loadError = nil
        }
    }

    /// Creates the regions directory if needed and loads existing region metadata.
    ///
    /// The app uses ``shared``. Tests pass a temporary directory.
    ///
    /// - Parameter documentsDirectory: Where the metadata file and `regions/` live.
    ///   Defaults to the app's Documents directory.
    init(documentsDirectory: URL = FileManager.default.urls(for: .documentDirectory, in: .userDomainMask).first!) {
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
    /// A download calls this first, so it fails before it fetches a tile it could not list.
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
            }
            throw error
        }
    }

    /// Saves a new or updated region to persistent storage.
    ///
    /// If a region with the same ID already exists, it is replaced. The updated
    /// list is written to the JSON metadata file and the ``regions`` property is refreshed.
    ///
    /// - Parameter region: The ``Region`` to save.
    /// - Throws: ``RegionListError`` when the stored list cannot be read or the new one
    ///   cannot be written. The stored list is then unchanged.
    func saveRegion(_ region: Region) throws {
        try updateList { all in
            all.removeAll { $0.id == region.id }
            all.append(region)
        }
    }

    /// Renames a region and persists the change to disk.
    ///
    /// Creates a copy of the region with the new name and saves it,
    /// replacing the existing entry. The caller should also trigger
    /// ``WatchConnectivityManager/sendAvailableRegions()`` to push
    /// the updated name to the watch.
    ///
    /// - Parameters:
    ///   - region: The region to rename.
    ///   - newName: The new name for the region.
    /// - Throws: As ``saveRegion(_:)``.
    func renameRegion(_ region: Region, to newName: String) throws {
        var updatedRegion = region
        updatedRegion.name = newName
        try saveRegion(updatedRegion)
    }

    /// Deletes a region and its associated MBTiles and routing files from disk.
    ///
    /// The region is taken off the list first. If that fails, the files are kept: a
    /// listed region without its map would be worse than a file that nothing lists.
    ///
    /// - Parameter region: The ``Region`` to delete.
    /// - Throws: As ``saveRegion(_:)``; the region's files are then kept. Or the file
    ///   system's error when the region is off the list but a file could not be deleted.
    func deleteRegion(_ region: Region) throws {
        try updateList { all in
            all.removeAll { $0.id == region.id }
        }

        let files = [
            regionsDirectory.appendingPathComponent(region.mbtilesFilename),
            regionsDirectory.appendingPathComponent(region.routingDbFilename)
        ]
        // The routing database is optional, so a missing file is not a failure.
        var firstFailure: Error?
        for url in files where fileManager.fileExists(atPath: url.path) {
            do {
                try fileManager.removeItem(at: url)
            } catch {
                print("Error deleting \(url.lastPathComponent): \(error.localizedDescription)")
                firstFailure = firstFailure ?? error
            }
        }
        if let firstFailure { throw firstFailure }
    }

    /// Deletes regions at the specified index offsets from the ``regions`` array.
    ///
    /// Convenience method for SwiftUI's `onDelete` modifier.
    ///
    /// - Parameter offsets: The index set of regions to delete.
    /// - Throws: As ``deleteRegion(_:)``, at the first region that cannot be deleted.
    func deleteRegions(at offsets: IndexSet) throws {
        // Taken before the first delete: each delete shifts the indices of `regions`.
        for region in offsets.map({ regions[$0] }) {
            try deleteRegion(region)
        }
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
    ///   - mbtilesURL: The URL of the downloaded MBTiles file.
    ///   - tileCount: The total number of tiles that were downloaded.
    /// - Returns: A fully populated ``Region`` ready to be saved.
    func createRegion(
        from request: RegionSelectionRequest,
        mbtilesURL: URL,
        tileCount: Int,
        hasRoutingData: Bool = false
    ) -> Region {
        let fileSize = (try? fileManager.attributesOfItem(atPath: mbtilesURL.path)[.size] as? Int64) ?? 0

        return Region(
            id: UUID(uuidString: mbtilesURL.deletingPathExtension().lastPathComponent) ?? UUID(),
            name: request.name,
            boundingBox: request.boundingBox,
            zoomLevels: request.zoomLevels,
            tileCount: tileCount,
            fileSizeBytes: fileSize,
            hasRoutingData: hasRoutingData
        )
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
