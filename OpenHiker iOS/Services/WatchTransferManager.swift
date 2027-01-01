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
import CoreLocation
import WatchConnectivity

/// Manages WatchConnectivity on the iOS side for transferring map data to Apple Watch.
///
/// This singleton handles:
/// - Activating and monitoring the ``WCSession``
/// - Transferring MBTiles and GPX files to the watch
/// - Tracking transfer status (queued, completed, failed)
/// - Sending lightweight messages and application context updates
/// - Receiving and responding to messages from the watch app
///
/// Transfer statuses are automatically cleaned up 5 seconds after successful completion.
final class WatchConnectivityManager: NSObject, ObservableObject {
    /// Shared singleton instance injected as an environment object throughout the app.
    static let shared = WatchConnectivityManager()

    /// Represents the lifecycle state of a file transfer to the watch.
    enum TransferStatus: Equatable {
        /// The transfer has been queued but not yet started by the system.
        case queued
        /// The transfer completed successfully.
        case completed
        /// The transfer failed with the given error message.
        case failed(String)
    }

    /// Whether an Apple Watch is currently paired with this iPhone.
    @Published var isPaired = false

    /// Whether the OpenHiker watch app is installed on the paired watch.
    @Published var isWatchAppInstalled = false

    /// Whether the watch app is currently reachable for live messaging.
    @Published var isReachable = false

    /// Currently active (in-progress) file transfers to the watch.
    @Published var pendingTransfers: [WCSessionFileTransfer] = []

    /// Transfer status for each region, keyed by region UUID.
    @Published var transferStatuses: [UUID: TransferStatus] = [:]

    /// The health relay that receives live health data from the watch.
    /// Set by the app entry point so watch health messages are forwarded.
    var healthRelay: WatchHealthRelay?

    /// The active WatchConnectivity session, or `nil` if not supported.
    private var session: WCSession?

    /// Shared elevation manager for on-demand routing data builds.
    ///
    /// Owned by this manager so SRTM elevation tile caches persist across
    /// multiple on-demand watch requests, avoiding redundant downloads.
    private let elevationManager = ElevationDataManager()

    /// Private initializer enforcing singleton pattern. Sets up and activates the WCSession.
    private override init() {
        super.init()
        setupSession()
    }

    /// Configures and activates the WatchConnectivity session.
    ///
    /// Sets this manager as the session delegate and activates it.
    /// Does nothing if WatchConnectivity is not supported on the current device.
    private func setupSession() {
        guard WCSession.isSupported() else {
            print("WatchConnectivity not supported on this device")
            return
        }

        session = WCSession.default
        session?.delegate = self
        session?.activate()
    }

    // MARK: - Public Methods

    /// Transfers an MBTiles file to the Apple Watch.
    ///
    /// The file is sent via `WCSession.transferFile()` with metadata containing the
    /// region ID, name, zoom levels, tile count, and bounding box. The transfer is
    /// marked as `.queued` immediately.
    ///
    /// After successful transfer, ``sendAvailableRegions()`` is called to update
    /// the watch's application context with the current list of available regions.
    ///
    /// - Parameters:
    ///   - url: The local file URL of the MBTiles database to transfer.
    ///   - metadata: The ``RegionMetadata`` describing the region being transferred.
    func transferMBTilesFile(at url: URL, metadata: RegionMetadata) {
        guard let session = session, session.activationState == .activated else {
            print("WCSession not activated")
            return
        }

        guard session.isPaired && session.isWatchAppInstalled else {
            print("No watch paired or watch app not installed (paired=\(session.isPaired) appInstalled=\(session.isWatchAppInstalled))")
            return
        }

        // Encode metadata to send with file
        let metadataDict: [String: Any] = [
            "type": "mbtiles",
            "regionId": metadata.id.uuidString,
            "name": metadata.name,
            "minZoom": metadata.minZoom,
            "maxZoom": metadata.maxZoom,
            "tileCount": metadata.tileCount,
            "north": metadata.boundingBox.north,
            "south": metadata.boundingBox.south,
            "east": metadata.boundingBox.east,
            "west": metadata.boundingBox.west,
            "hasRoutingData": metadata.hasRoutingData
        ]

        let transfer = session.transferFile(url, metadata: metadataDict)
        DispatchQueue.main.async {
            self.pendingTransfers.append(transfer)
            self.transferStatuses[metadata.id] = .queued
        }

        print("Started transfer: \(url.lastPathComponent)")
        sendAvailableRegions()
    }

    /// Transfers a single region to the Apple Watch along with its routing database
    /// and all associated planned routes.
    ///
    /// This is the preferred method for sending a specific region to the watch.
    /// It bundles:
    /// 1. The MBTiles tile database
    /// 2. The routing graph database (if the region has routing data)
    /// 3. All ``PlannedRoute`` objects whose `regionId` matches this region
    ///
    /// If the region lacks tiles, ``RegionCompleter`` tries to get them, at once unless the map
    /// server is to be left alone, and sends the region again when it has them.
    ///
    /// - Parameters:
    ///   - region: The ``Region`` to transfer.
    ///   - storage: The ``RegionStorage`` instance to read files from.
    func transferRegionWithRoutes(_ region: Region, storage: RegionStorage) {
        let mbtilesURL = storage.mbtilesURL(for: region)
        guard FileManager.default.fileExists(atPath: mbtilesURL.path) else {
            print("MBTiles file not found for region \(region.name)")
            return
        }

        let metadata = storage.metadata(for: region)
        transferMBTilesFile(at: mbtilesURL, metadata: metadata)

        // Get the missing tiles; the complete region is then sent again (#141)
        if region.tilesToFetch > 0 {
            Task { await RegionCompleter.shared.start() }
        }

        // Transfer the routing database if the region has routing data
        if region.hasRoutingData {
            let routingURL = storage.routingDbURL(for: region)
            if FileManager.default.fileExists(atPath: routingURL.path) {
                transferRoutingDatabase(at: routingURL, metadata: metadata)
            }
        }

        // Transfer all planned routes associated with this region
        let plannedRoutes: [PlannedRoute]
        do {
            plannedRoutes = try PlannedRouteStore.shared.fetchForRegion(region.id)
        } catch {
            // Tiles and routing data are already queued; the routes are not. loadAll() publishes
            // the folder error in PlannedRouteStore.loadErrors, which the route list shows.
            print("Cannot read planned routes for region \(region.name): \(error.localizedDescription)")
            PlannedRouteStore.shared.loadAll()
            return
        }
        for route in plannedRoutes {
            if let fileURL = PlannedRouteStore.shared.fileURL(for: route.id) {
                sendPlannedRouteToWatch(fileURL: fileURL, route: route)
            }
        }

        if !plannedRoutes.isEmpty {
            print("Queued \(plannedRoutes.count) planned route(s) for region \(region.name)")
        }
    }

    /// Transfers all downloaded regions to the Apple Watch.
    ///
    /// Loads all regions from ``RegionStorage``, then initiates a file transfer
    /// for each one whose MBTiles file exists on disk.
    func syncAllRegionsToWatch() {
        guard let session = session, session.activationState == .activated,
              session.isPaired, session.isWatchAppInstalled else {
            print("Cannot sync: session not ready, no watch paired, or watch app not installed")
            return
        }

        let storage = RegionStorage.shared
        storage.loadRegions()

        for region in storage.regions {
            let mbtilesURL = storage.mbtilesURL(for: region)
            guard FileManager.default.fileExists(atPath: mbtilesURL.path) else { continue }
            let metadata = storage.metadata(for: region)
            transferMBTilesFile(at: mbtilesURL, metadata: metadata)
        }
    }

    /// Transfers a routing graph database file to the Apple Watch.
    ///
    /// The file is sent via `WCSession.transferFile()` with metadata containing
    /// the region ID and a type marker so the watch can route the file to the
    /// correct storage location (`Documents/regions/<uuid>.routing.db`).
    ///
    /// - Parameters:
    ///   - url: The local file URL of the `.routing.db` file.
    ///   - metadata: The ``RegionMetadata`` describing the region.
    func transferRoutingDatabase(at url: URL, metadata: RegionMetadata) {
        guard let session = session, session.activationState == .activated else {
            print("WCSession not activated")
            return
        }

        guard session.isPaired && session.isWatchAppInstalled else {
            print("No watch paired or watch app not installed")
            return
        }

        let metadataDict: [String: Any] = [
            "type": "routingdb",
            "regionId": metadata.id.uuidString,
            "name": metadata.name
        ]

        let transfer = session.transferFile(url, metadata: metadataDict)
        DispatchQueue.main.async {
            self.pendingTransfers.append(transfer)
        }

        print("Started routing database transfer: \(url.lastPathComponent)")
    }

    /// Transfers a planned route JSON file to the Apple Watch.
    ///
    /// The file is sent via `WCSession.transferFile()` with metadata containing
    /// a `type: "plannedRoute"` marker, the route ID, and the route name.
    /// The watch's ``WatchConnectivityReceiver`` decodes the JSON and stores
    /// it in the local ``PlannedRouteStore``.
    ///
    /// - Parameters:
    ///   - fileURL: The local file URL of the JSON-encoded ``PlannedRoute``.
    ///   - route: The ``PlannedRoute`` being transferred (for metadata).
    func sendPlannedRouteToWatch(fileURL: URL, route: PlannedRoute) {
        guard let session = session, session.activationState == .activated else {
            print("WCSession not activated")
            return
        }

        guard session.isPaired && session.isWatchAppInstalled else {
            print("No watch paired or watch app not installed")
            return
        }

        let metadataDict: [String: Any] = [
            "type": "plannedRoute",
            "routeId": route.id.uuidString,
            "name": route.name
        ]

        let transfer = session.transferFile(fileURL, metadata: metadataDict)
        DispatchQueue.main.async {
            self.pendingTransfers.append(transfer)
        }

        print("Started planned route transfer: \(route.name) (\(route.id.uuidString))")
    }

    /// Transfers a GPX route file to the Apple Watch.
    ///
    /// - Parameters:
    ///   - url: The local file URL of the GPX file.
    ///   - routeName: A human-readable name for the route.
    func transferGPXFile(at url: URL, routeName: String) {
        guard let session = session, session.activationState == .activated else {
            print("WCSession not activated")
            return
        }

        let metadataDict: [String: Any] = [
            "type": "gpx",
            "name": routeName
        ]

        let transfer = session.transferFile(url, metadata: metadataDict)
        DispatchQueue.main.async {
            self.pendingTransfers.append(transfer)
        }
    }

    /// Sends a lightweight dictionary message to the watch app.
    ///
    /// The watch must be reachable (app running in foreground) for this to succeed.
    /// For background communication, use ``updateApplicationContext(_:)`` instead.
    ///
    /// - Parameters:
    ///   - message: The message dictionary to send.
    ///   - replyHandler: Optional callback for the watch's reply.
    func sendMessage(_ message: [String: Any], replyHandler: (([String: Any]) -> Void)? = nil) {
        guard let session = session, session.isReachable else {
            print("Watch not reachable")
            return
        }

        session.sendMessage(message, replyHandler: replyHandler) { error in
            print("Error sending message: \(error.localizedDescription)")
        }
    }

    /// Updates the watch's application context with the provided dictionary.
    ///
    /// Application context is delivered to the watch the next time it wakes,
    /// even if the watch app is not currently running. Only the most recent
    /// context is delivered (previous updates are replaced).
    ///
    /// - Parameter context: The context dictionary to send.
    func updateApplicationContext(_ context: [String: Any]) {
        guard let session = session, session.activationState == .activated,
              session.isWatchAppInstalled else {
            return
        }

        do {
            try session.updateApplicationContext(context)
        } catch {
            print("Error updating application context: \(error.localizedDescription)")
        }
    }
}

// MARK: - WCSessionDelegate

extension WatchConnectivityManager: WCSessionDelegate {
    /// Called when the WCSession activation completes.
    ///
    /// Updates published properties with the current watch state and recovers
    /// any outstanding file transfers from previous sessions. If a watch is
    /// paired with the app installed, sends the available regions context.
    func session(_ session: WCSession, activationDidCompleteWith activationState: WCSessionActivationState, error: Error?) {
        DispatchQueue.main.async {
            self.isPaired = session.isPaired
            self.isWatchAppInstalled = session.isWatchAppInstalled
            self.isReachable = session.isReachable
        }

        if let error = error {
            print("WCSession activation error: \(error.localizedDescription)")
        } else {
            print("WCSession activated: state=\(activationState.rawValue) paired=\(session.isPaired) appInstalled=\(session.isWatchAppInstalled) reachable=\(session.isReachable)")
            // Recover any outstanding transfers from previous sessions
            let outstanding = session.outstandingFileTransfers
            if !outstanding.isEmpty {
                print("Found \(outstanding.count) outstanding file transfers")
                DispatchQueue.main.async {
                    self.pendingTransfers = outstanding
                }
            }
            if session.isPaired && session.isWatchAppInstalled {
                sendAvailableRegions()
            }
        }
    }

    /// Called when the session becomes inactive (e.g., during watch switching).
    func sessionDidBecomeInactive(_ session: WCSession) {
        print("WCSession became inactive")
    }

    /// Called when the session deactivates. Re-activates to support watch switching.
    func sessionDidDeactivate(_ session: WCSession) {
        print("WCSession deactivated")
        // Reactivate for switching watches
        session.activate()
    }

    /// Called when watch reachability changes (watch app enters/exits foreground).
    func sessionReachabilityDidChange(_ session: WCSession) {
        DispatchQueue.main.async {
            self.isReachable = session.isReachable
        }
    }

    /// Called when watch pairing or app installation state changes.
    ///
    /// Updates published properties and sends available regions if the watch
    /// is newly paired with the app installed.
    func sessionWatchStateDidChange(_ session: WCSession) {
        DispatchQueue.main.async {
            self.isPaired = session.isPaired
            self.isWatchAppInstalled = session.isWatchAppInstalled
        }
        print("Watch state changed: paired=\(session.isPaired) appInstalled=\(session.isWatchAppInstalled)")
        if session.isPaired && session.isWatchAppInstalled {
            sendAvailableRegions()
        }
    }

    // MARK: - File Transfer Callbacks

    /// Called when a file transfer to the watch finishes (either successfully or with an error).
    ///
    /// Removes the transfer from ``pendingTransfers`` and updates ``transferStatuses``.
    /// Successful transfers are automatically removed from the status dictionary after 5 seconds.
    func session(_ session: WCSession, didFinish fileTransfer: WCSessionFileTransfer, error: Error?) {
        let regionIdString = fileTransfer.file.metadata?["regionId"] as? String
        let regionId = regionIdString.flatMap { UUID(uuidString: $0) }

        DispatchQueue.main.async {
            self.pendingTransfers.removeAll { $0 === fileTransfer }

            if let regionId = regionId {
                if let error = error {
                    self.transferStatuses[regionId] = .failed(error.localizedDescription)
                } else {
                    self.transferStatuses[regionId] = .completed
                    DispatchQueue.main.asyncAfter(deadline: .now() + 5) {
                        if self.transferStatuses[regionId] == .completed {
                            self.transferStatuses.removeValue(forKey: regionId)
                        }
                    }
                }
            }
        }

        if let error = error {
            print("File transfer failed: \(error.localizedDescription)")
        } else {
            print("File transfer completed: \(fileTransfer.file.fileURL.lastPathComponent)")
        }
    }

    // MARK: - File Reception (from Watch)

    /// Called when a file is received from the watch via `WCSession.transferFile()`.
    ///
    /// Routes the file to the appropriate handler based on the `type` field in metadata:
    /// - `"savedRoute"`: Decodes the JSON route data and inserts it into ``RouteStore``
    func session(_ session: WCSession, didReceive file: WCSessionFile) {
        guard let metadata = file.metadata else {
            print("Received file from watch without metadata")
            return
        }

        let fileType = metadata["type"] as? String ?? "unknown"

        switch fileType {
        case "savedRoute":
            handleReceivedRoute(file: file, metadata: metadata)
        default:
            print("Received unknown file type from watch: \(fileType)")
        }
    }

    /// Processes a received saved route file from the Apple Watch.
    ///
    /// The file contains a JSON-encoded ``SavedRoute`` (including compressed track data).
    /// Decodes it and inserts into the local ``RouteStore``.
    ///
    /// - Parameters:
    ///   - file: The received WCSession file containing JSON route data.
    ///   - metadata: The transfer metadata dictionary with the route ID.
    private func handleReceivedRoute(file: WCSessionFile, metadata: [String: Any]) {
        let routeIdString = metadata["routeId"] as? String ?? "unknown"
        let isLiveSync = metadata["isLiveSync"] as? String == "true"

        do {
            let jsonData = try Data(contentsOf: file.fileURL)

            let decoder = JSONDecoder()
            decoder.dateDecodingStrategy = .iso8601
            let route = try decoder.decode(SavedRoute.self, from: jsonData)

            try RouteStore.shared.insert(route)
            if isLiveSync {
                print("Live sync update from watch: \(routeIdString) — \(route.name)")
            } else {
                print("Received and saved route from watch: \(routeIdString) — \(route.name)")
            }
        } catch {
            print("Error processing received route \(routeIdString): \(error.localizedDescription)")
        }
    }

    // MARK: - Message Handling

    /// Handles incoming messages from the watch (no reply expected).
    ///
    /// Supports:
    /// - `"requestRegions"`: Responds by sending the available regions via application context.
    /// - `"healthUpdate"`: Forwards live health data to ``WatchHealthRelay``.
    /// - `"healthStopped"`: Clears health data when the watch workout ends.
    func session(_ session: WCSession, didReceiveMessage message: [String: Any]) {
        // Handle messages from watch (e.g., sync requests, health updates)
        if let action = message["action"] as? String {
            switch action {
            case "requestRegions":
                sendAvailableRegions()
            case "healthUpdate":
                handleHealthUpdate(message)
            case "healthStopped":
                Task { @MainActor in
                    healthRelay?.clearAll()
                }
            default:
                break
            }
        }
    }

    /// Processes a health data update message from the watch.
    ///
    /// Extracts heart rate, SpO2, and UV index values from the message
    /// dictionary and forwards them to the ``WatchHealthRelay``.
    ///
    /// - Parameter message: The message dictionary from the watch.
    private func handleHealthUpdate(_ message: [String: Any]) {
        let heartRate = message["heartRate"] as? Double
        let spO2 = message["spO2"] as? Double
        let uvIndex = message["uvIndex"] as? Int

        Task { @MainActor in
            healthRelay?.update(heartRate: heartRate, spO2: spO2, uvIndex: uvIndex)
        }
    }

    /// Handles incoming messages from the watch that expect a reply.
    ///
    /// Supports:
    /// - `"ping"`: Replies with `["status": "ok", "timestamp": <current_time>]`.
    /// - `"requestRegionForLocation"`: Finds the largest downloaded region covering
    ///   the given coordinate and transfers it; falls back to on-demand tile download.
    /// - `"requestTilesForLocation"`: Downloads new tiles for the location.
    func session(_ session: WCSession, didReceiveMessage message: [String: Any], replyHandler: @escaping ([String: Any]) -> Void) {
        print("Received message with reply handler: \(message)")

        if let action = message["action"] as? String {
            switch action {
            case "ping":
                replyHandler(["status": "ok", "timestamp": Date().timeIntervalSince1970])
            case "requestRegionForLocation":
                handleRegionForLocationRequest(message, replyHandler: replyHandler)
            case "requestTilesForLocation":
                replyAndDownloadTiles(message, replyHandler: replyHandler)
            default:
                replyHandler(["status": "unknown_action"])
            }
        }
    }

    // MARK: - Region-for-Location Request

    /// Handles a request from the watch for an existing region covering a GPS coordinate.
    ///
    /// Searches all downloaded regions on the phone for ones whose bounding box contains
    /// the given coordinate. If multiple regions match, the largest by area is chosen
    /// (most map coverage is most useful). The full region is transferred with its routing
    /// database and planned routes via ``transferRegionWithRoutes(_:storage:)``.
    ///
    /// If no existing region covers the location, falls back to the on-demand tile
    /// download via ``handleTileRequest(_:)``.
    ///
    /// - Parameters:
    ///   - message: The message dictionary containing `lat` and `lon`.
    ///   - replyHandler: The reply handler to inform the watch of the result.
    private func handleRegionForLocationRequest(_ message: [String: Any], replyHandler: @escaping ([String: Any]) -> Void) {
        guard let lat = message["lat"] as? Double,
              let lon = message["lon"] as? Double else {
            replyHandler(["status": "error", "reason": "missing lat/lon"])
            return
        }

        let coordinate = CLLocationCoordinate2D(latitude: lat, longitude: lon)
        let storage = RegionStorage.shared
        storage.loadRegions()

        // Find all regions whose bounding box contains the coordinate
        let matchingRegions = storage.regions.filter { $0.boundingBox.contains(coordinate) }

        if let bestRegion = matchingRegions.max(by: { $0.boundingBox.areaKm2 < $1.boundingBox.areaKm2 }) {
            let mbtilesURL = storage.mbtilesURL(for: bestRegion)
            guard FileManager.default.fileExists(atPath: mbtilesURL.path) else {
                // MBTiles file missing on disk — fall back to tile download
                print("Region \(bestRegion.name) matches but MBTiles file missing, falling back to tile download")
                replyAndDownloadTiles(message, replyHandler: replyHandler)
                return
            }

            print("Found existing region '\(bestRegion.name)' (\(String(format: "%.0f", bestRegion.boundingBox.areaKm2)) km²) covering (\(lat), \(lon))")
            replyHandler(["status": "transferring", "regionId": bestRegion.id.uuidString])
            transferRegionWithRoutes(bestRegion, storage: storage)
        } else {
            // No existing region covers this location — fall back to on-demand tile download
            print("No existing region covers (\(lat), \(lon)), falling back to tile download")
            replyAndDownloadTiles(message, replyHandler: replyHandler)
        }
    }

    /// Answers a watch request that needs new tiles, then starts the download.
    ///
    /// The download would have to be added to the region list, so a list that cannot be
    /// read is answered with `"error"` and the reason. The watch then stops waiting for
    /// tiles that will not come. Otherwise the answer is `"downloading"`.
    ///
    /// - Parameters:
    ///   - message: The message dictionary containing `lat`, `lon`, and `radiusKm`.
    ///   - replyHandler: The reply handler to inform the watch of the result.
    private func replyAndDownloadTiles(_ message: [String: Any], replyHandler: @escaping ([String: Any]) -> Void) {
        do {
            try RegionStorage.shared.loadRegionsOrThrow()
        } catch {
            print("Watch tile request refused: \(error.localizedDescription)")
            replyHandler(["status": "error", "reason": error.localizedDescription])
            return
        }
        replyHandler(["status": "downloading"])
        handleTileRequest(message)
    }

    // MARK: - On-Demand Tile Request

    /// Handles a tile download request from the watch.
    ///
    /// First checks whether an existing region already covers the requested
    /// coordinate. If so, transfers it (with routing data) instead of
    /// re-downloading. Otherwise downloads map tiles for the given GPS location
    /// at zoom levels 12-15, packages them as an MBTiles file, creates a
    /// region, and transfers it to the watch. After tiles are transferred,
    /// kicks off a background task to build routing data and transfer it
    /// separately.
    ///
    /// A download that fails, or whose region cannot be added to the region list, is
    /// logged and leaves no file behind (#140), and the tiles a finished download could
    /// not get are logged too; the watch is not told (#82). A region with missing tiles is
    /// still saved and sent. ``RegionCompleter`` gets the missing tiles and then sends the
    /// region again.
    ///
    /// - Parameter message: The message dictionary containing `lat`, `lon`, and `radiusKm`.
    private func handleTileRequest(_ message: [String: Any]) {
        guard let lat = message["lat"] as? Double,
              let lon = message["lon"] as? Double else {
            print("Invalid tile request: missing lat/lon")
            return
        }

        // Check whether an existing region already covers this coordinate
        let coordinate = CLLocationCoordinate2D(latitude: lat, longitude: lon)
        let storage = RegionStorage.shared
        storage.loadRegions()

        let matchingRegions = storage.regions.filter { $0.boundingBox.contains(coordinate) }
        if let bestRegion = matchingRegions.max(by: { $0.boundingBox.areaKm2 < $1.boundingBox.areaKm2 }) {
            let mbtilesURL = storage.mbtilesURL(for: bestRegion)
            if FileManager.default.fileExists(atPath: mbtilesURL.path) {
                print("Found existing region '\(bestRegion.name)' covering (\(lat), \(lon)), transferring instead of downloading")
                transferRegionWithRoutes(bestRegion, storage: storage)
                return
            }
        }

        let radiusKm = min(message["radiusKm"] as? Double ?? 5.0, 10.0)
        let radiusMeters = radiusKm * 1000.0

        let center = CLLocationCoordinate2D(latitude: lat, longitude: lon)
        let bbox = BoundingBox(center: center, radiusMeters: radiusMeters)

        let dateStr: String = {
            let formatter = DateFormatter()
            formatter.dateStyle = .short
            formatter.timeStyle = .short
            return formatter.string(from: Date())
        }()

        let request = RegionSelectionRequest(
            name: "Watch — \(dateStr)",
            boundingBox: bbox,
            zoomLevels: 12...15,
            includeContours: false,
            includeRoutingData: false
        )

        print("Processing tile request from watch: center=(\(lat), \(lon)) radius=\(radiusKm)km")

        Task {
            do {
                // Fail before downloading: a region cannot be added to a list that cannot be read (#125)
                try storage.loadRegionsOrThrow()

                let downloader = TileDownloader()
                let download = try await downloader.downloadRegion(request) { progress in
                    print("Watch tile request: \(progress.downloadedTiles)/\(progress.totalTiles) tiles")
                }

                await RegionCompleter.shared.tilesFetched(download)
                let region = storage.createRegion(from: request, download: download)
                try storage.saveDownloadedRegion(region)
                await RegionCompleter.shared.downloadEnded(download)

                // Transfer tiles immediately so the watch gets a usable map ASAP
                let metadata = storage.metadata(for: region)
                transferMBTilesFile(at: download.fileURL, metadata: metadata)

                print("Watch tile request complete: \(region.name) transferred to watch")

                // Build and transfer routing data in background
                Task {
                    await self.buildAndTransferRoutingData(
                        boundingBox: bbox,
                        region: region
                    )
                }
            } catch {
                await RegionCompleter.shared.downloadFailed(error)
                print("Watch tile request failed: \(error.localizedDescription)")
            }
        }
    }

    // MARK: - On-Demand Routing Data Build

    /// Builds routing data for an on-demand region and transfers it to the watch.
    ///
    /// Runs after tiles have already been transferred. Downloads OSM trail data,
    /// builds the routing graph with elevation data, updates the region metadata,
    /// and sends the routing database to the watch.
    ///
    /// If the build fails, the error is logged but the region remains functional
    /// with map tiles only (non-fatal). This matches the error-handling convention
    /// used in ``iOSNavigationView`` and ``RegionSelectorView``. The same happens if the
    /// region list cannot be saved, or if the region was deleted during the build: the
    /// built routing database is deleted.
    ///
    /// - Parameters:
    ///   - boundingBox: The geographic area for trail data and routing.
    ///   - region: The region saved earlier (with `hasRoutingData == false`).
    private func buildAndTransferRoutingData(
        boundingBox: BoundingBox,
        region: Region
    ) async {
        let storage = RegionStorage.shared
        let routingDbURL = storage.routingDbURL(for: region)

        do {
            print("Building routing data for \(region.name)...")

            // Step 1: Download and parse OSM trail data
            let osmDownloader = OSMDataDownloader()
            let (nodes, ways) = try await osmDownloader.downloadAndParseTrailData(
                boundingBox: boundingBox
            ) { description, progress in
                print("  OSM download: \(description) (\(Int(progress * 100))%)")
            }

            print("  Downloaded \(nodes.count) nodes and \(ways.count) trails")

            // Step 2: Build routing graph with elevation data
            let graphBuilder = RoutingGraphBuilder()
            try await graphBuilder.buildGraph(
                ways: ways,
                nodes: nodes,
                elevationManager: elevationManager,
                outputPath: routingDbURL.path,
                boundingBox: boundingBox
            ) { description, progress in
                print("  Routing graph: \(description) (\(Int(progress * 100))%)")
            }

            // Release elevation tile memory cache now that graph is built
            await elevationManager.clearMemoryCache()

            print("Routing graph built successfully: \(routingDbURL.path)")

            // Step 3: Update region metadata to reflect routing data availability. The
            // stored region is changed, not the copy from before the build.
            guard let updatedRegion = try storage.markRoutingDataBuilt(for: region.id) else {
                print("Region \(region.name) was deleted during the routing build, discarding its routing data")
                try? FileManager.default.removeItem(at: routingDbURL)
                return
            }

            // Step 4: Transfer routing database to watch
            let metadata = storage.metadata(for: updatedRegion)
            transferRoutingDatabase(at: routingDbURL, metadata: metadata)

            // Step 5: Update watch application context with updated region info
            sendAvailableRegions()

            print("Routing data for \(region.name) transferred to watch")
        } catch {
            print("Routing data build failed for \(region.name) (non-fatal): \(error.localizedDescription)")
            try? FileManager.default.removeItem(at: routingDbURL)
        }
    }

    // MARK: - Waypoint Sync

    /// Sends a waypoint to the Apple Watch via `transferUserInfo`.
    ///
    /// Uses queued delivery which is reliable even when the watch app is not
    /// running. The waypoint's dictionary representation includes a `"type": "waypoint"`
    /// key for routing on the receiving side. If a thumbnail is provided, it is
    /// included as `"thumbnailData"` in the transfer.
    ///
    /// - Parameters:
    ///   - waypoint: The ``Waypoint`` to sync to the watch.
    ///   - thumbnail: Optional 100x100 JPEG thumbnail data.
    func sendWaypointToWatch(_ waypoint: Waypoint, thumbnail: Data?) {
        guard let session = session, session.activationState == .activated else {
            print("WCSession not activated, cannot sync waypoint to watch")
            return
        }

        guard session.isPaired && session.isWatchAppInstalled else {
            print("No watch paired or app not installed, skipping waypoint sync")
            return
        }

        var userInfo = waypoint.toDictionary()
        userInfo["type"] = "waypoint"
        if let thumbnail = thumbnail {
            userInfo["thumbnailData"] = thumbnail
        }

        session.transferUserInfo(userInfo)
        print("Queued waypoint sync to watch: \(waypoint.id.uuidString)")
    }

    // MARK: - User Info Reception (Waypoint Sync from Watch)

    /// Called when the watch sends userInfo (used for waypoint sync).
    ///
    /// Checks for `"type": "waypoint"` and decodes the waypoint dictionary.
    /// Inserts the waypoint into the local ``WaypointStore`` so it appears on
    /// the iPhone map.
    func session(_ session: WCSession, didReceiveUserInfo userInfo: [String: Any] = [:]) {
        guard let type = userInfo["type"] as? String, type == "waypoint" else {
            print("Received unknown userInfo type from watch")
            return
        }

        guard let waypoint = Waypoint.fromDictionary(userInfo) else {
            print("Failed to decode waypoint from watch userInfo")
            return
        }

        do {
            try WaypointStore.shared.insert(waypoint)
            print("Received and saved waypoint from watch: \(waypoint.id.uuidString)")
            DispatchQueue.main.async {
                NotificationCenter.default.post(name: .waypointSyncReceived, object: nil)
            }
        } catch {
            print("Error saving received waypoint: \(error.localizedDescription)")
        }
    }

    // MARK: - Private Helpers

    /// Sends the list of all downloaded regions to the watch via application context.
    ///
    /// Loads all regions from ``RegionStorage``, converts each to a dictionary
    /// representation, and updates the application context so the watch can display
    /// available regions even when the iOS app is not running.
    /// Sends the current region list to the watch.
    ///
    /// Called internally after transfers and externally after region renames
    /// so the watch reflects the updated names.
    func sendAvailableRegions() {
        let storage = RegionStorage.shared
        storage.loadRegions()

        let regionDicts: [[String: Any]] = storage.regions.map { region in
            let metadata = storage.metadata(for: region)
            return [
                "regionId": metadata.id.uuidString,
                "name": metadata.name,
                "minZoom": metadata.minZoom,
                "maxZoom": metadata.maxZoom,
                "tileCount": metadata.tileCount,
                "north": metadata.boundingBox.north,
                "south": metadata.boundingBox.south,
                "east": metadata.boundingBox.east,
                "west": metadata.boundingBox.west,
                "hasRoutingData": metadata.hasRoutingData
            ]
        }

        updateApplicationContext(["availableRegions": regionDicts])
    }
}
