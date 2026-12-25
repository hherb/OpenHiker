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

/// Why the list of downloaded regions could not be read or saved.
///
/// The messages are shown to the user as they are.
enum RegionListError: LocalizedError, Equatable {
    /// The list file exists but cannot be read or decoded. The value is the reason.
    case unreadable(String)

    /// The list could not be written. The value is the reason.
    case unwritable(String)

    /// What an unreadable list means for the user. Shown under the read error in the iOS
    /// and macOS region lists.
    static let unreadableAdvice = "The map files are still on this device. "
        + "Until the list can be read, regions cannot be added, renamed or deleted."

    /// The message shown to the user: what failed, then the reason.
    var errorDescription: String? {
        switch self {
        case .unreadable(let reason):
            return "Cannot read the list of downloaded regions: \(reason)"
        case .unwritable(let reason):
            return "Cannot save the list of downloaded regions: \(reason)"
        }
    }
}

/// Reads and writes `regions_metadata.json`, the JSON array that lists the downloaded
/// regions (``Region`` on iOS and macOS, ``RegionMetadata`` on watchOS).
///
/// The rule it enforces (#125, as Android's `RegionRepository`, #123): a list that exists
/// but cannot be read is never written over. Reading it as an empty list would make the next
/// save drop every region from the list while their map files stay on disk.
enum RegionListFile {
    /// Name of the list file inside the app's Documents directory.
    static let fileName = "regions_metadata.json"

    /// The bytes JSON counts as whitespace: space, tab, line feed and carriage return.
    private static let jsonWhitespace: Set<UInt8> = [0x20, 0x09, 0x0A, 0x0D]

    /// Makes ``update(at:_:)`` one step at a time, so two threads that change the list at
    /// once cannot each read the old list and then lose the other's change. One lock for
    /// the whole process, whatever the file.
    ///
    /// Reads take no lock: the write is an atomic rename, so a reader sees the old list or
    /// the new one.
    private static let lock = NSLock()

    /// Reads the list.
    ///
    /// - Parameter url: The list file.
    /// - Returns: The stored items. Empty when the file is missing, or when it is blank: a
    ///   blank file holds no regions to lose, and older versions of the app wrote the file
    ///   in place (not atomically), so a crash in the middle of a write could leave it empty.
    /// - Throws: ``RegionListError/unreadable(_:)`` when the file exists but cannot be read
    ///   or decoded. The reason is logged too.
    static func load<Item: Decodable>(from url: URL) throws -> [Item] {
        guard FileManager.default.fileExists(atPath: url.path) else { return [] }
        do {
            let data = try Data(contentsOf: url)
            if data.allSatisfy({ jsonWhitespace.contains($0) }) {
                print("Region list \(url.path) is blank, read as an empty list")
                return []
            }
            return try JSONDecoder().decode([Item].self, from: data)
        } catch {
            print("Cannot read region list \(url.path): \(error)")
            throw RegionListError.unreadable(error.localizedDescription)
        }
    }

    /// Writes the list to a temporary file and renames it over the old one (`.atomic`), so
    /// a failed write never destroys the stored list.
    ///
    /// Private, because it does not read the stored list first: every change goes through
    /// ``update(at:_:)``, which refuses an unreadable list.
    ///
    /// - Parameters:
    ///   - items: The regions to store.
    ///   - url: The list file.
    /// - Throws: ``RegionListError/unwritable(_:)``. The reason is logged too.
    private static func save<Item: Encodable>(_ items: [Item], to url: URL) throws {
        do {
            try JSONEncoder().encode(items).write(to: url, options: .atomic)
        } catch {
            print("Cannot write region list \(url.path): \(error)")
            throw RegionListError.unwritable(error.localizedDescription)
        }
    }

    /// Reads the list, applies `change` and writes the result, all under ``lock``.
    ///
    /// - Parameters:
    ///   - url: The list file.
    ///   - change: Edits the stored items in place. It must not call `update` itself: the
    ///     lock is not recursive.
    /// - Returns: The list as written.
    /// - Throws: ``RegionListError``. The file is then left as it was, so an unreadable
    ///   list is never replaced.
    @discardableResult
    static func update<Item: Codable>(at url: URL, _ change: (inout [Item]) -> Void) throws -> [Item] {
        lock.lock()
        defer { lock.unlock() }
        var items: [Item] = try load(from: url)
        change(&items)
        try save(items, to: url)
        return items
    }
}
