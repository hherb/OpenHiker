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

import SwiftUI
import WatchConnectivity
import HealthKit
import os

/// The main entry point for the OpenHiker watchOS app.
///
/// This standalone watch app provides offline hiking navigation using pre-downloaded
/// map tiles rendered via SpriteKit. It receives map data from the iOS companion app
/// through WatchConnectivity.
///
/// Six environment objects are injected into the view hierarchy:
/// - ``LocationManager``: Provides GPS location, heading, and track recording
/// - ``WatchConnectivityReceiver``: Handles file reception from the iOS app
/// - ``HealthKitManager``: Manages HealthKit workouts, heart rate, and SpO2
/// - ``RouteGuidance``: Turn-by-turn navigation engine for planned routes
/// - ``UVIndexManager``: Real-time UV index via WeatherKit
/// - ``BatteryMonitor``: Low-battery detection and tracking mode transition
@main
struct OpenHikerWatchApp: App {
    /// GPS location and heading manager for the watch.
    @StateObject private var locationManager = LocationManager()

    /// Singleton receiver for files and messages from the iOS companion app.
    @StateObject private var connectivityManager = WatchConnectivityReceiver.shared

    /// HealthKit manager for workout sessions, heart rate, and SpO2.
    @StateObject private var healthKitManager = HealthKitManager()

    /// Route guidance engine for turn-by-turn navigation on the watch.
    @StateObject private var routeGuidance = RouteGuidance()

    /// UV index manager for real-time UV exposure data via WeatherKit.
    @StateObject private var uvIndexManager = UVIndexManager()

    /// Battery monitor for low-battery tracking mode.
    @StateObject private var batteryMonitor = BatteryMonitor()

    /// Whether the track recovery alert is displayed on launch.
    @State private var showTrackRecoveryAlert = false

    /// Whether the recovery error alert is displayed.
    @State private var showRecoveryError = false

    /// The error message for the recovery error alert.
    @State private var recoveryErrorMessage = ""

    /// Description of the recoverable track for the recovery alert.
    @State private var recoveryDescription = ""

    /// Logger for app-level events.
    private static let logger = Logger(
        subsystem: "com.openhiker.watchos",
        category: "WatchApp"
    )

    var body: some Scene {
        WindowGroup {
            WatchContentView()
                .environmentObject(locationManager)
                .environmentObject(connectivityManager)
                .environmentObject(healthKitManager)
                .environmentObject(routeGuidance)
                .environmentObject(uvIndexManager)
                .environmentObject(batteryMonitor)
                .onAppear {
                    initializeWaypointStore()
                    initializeRouteStore()
                    initializePlannedRouteStore()
                    checkForTrackRecovery()
                }
                .onReceive(
                    healthKitManager.$currentHeartRate
                        .merge(with: healthKitManager.$currentSpO2)
                        .merge(with: uvIndexManager.$currentUVIndex.map { $0.map(Double.init) })
                        .debounce(for: .milliseconds(250), scheduler: DispatchQueue.main)
                ) { _ in
                    relayHealthDataToPhone()
                }
                .onReceive(healthKitManager.$workoutActive) { active in
                    if !active {
                        connectivityManager.sendHealthStopped()
                    }
                }
                .alert("Recover Track?", isPresented: $showTrackRecoveryAlert) {
                    Button("Recover & Save") {
                        recoverAndSaveTrack()
                    }
                    Button("Discard", role: .destructive) {
                        TrackRecoveryManager.clearRecoveryState()
                    }
                } message: {
                    Text(recoveryDescription)
                }
                .alert("Recovery Failed", isPresented: $showRecoveryError) {
                    Button("OK", role: .cancel) {}
                } message: {
                    Text(recoveryErrorMessage)
                }
        }
    }

    /// Relays the current health data (heart rate, SpO2, UV) to the paired iPhone.
    ///
    /// Only sends when the watch has an active workout, ensuring the iPhone only
    /// receives health data during an active hike. Uses live messaging so stale
    /// data is not queued.
    private func relayHealthDataToPhone() {
        guard healthKitManager.workoutActive else { return }

        connectivityManager.sendHealthUpdate(
            heartRate: healthKitManager.currentHeartRate,
            spO2: healthKitManager.currentSpO2,
            uvIndex: uvIndexManager.currentUVIndex
        )
    }

    /// Opens the shared ``WaypointStore`` database so it's ready for CRUD operations.
    ///
    /// Called once on app launch. Errors are logged but not fatal — the app can
    /// still function without waypoints.
    private func initializeWaypointStore() {
        do {
            try WaypointStore.shared.open()
        } catch {
            print("Error opening WaypointStore: \(error.localizedDescription)")
        }
    }

    /// Opens the shared ``RouteStore`` database so it's ready for CRUD operations.
    ///
    /// Called once on app launch. Errors are logged but not fatal — the app can
    /// still function without saved routes.
    private func initializeRouteStore() {
        do {
            try RouteStore.shared.open()
        } catch {
            print("Error opening RouteStore: \(error.localizedDescription)")
        }
    }

    /// Loads all saved planned routes into the ``PlannedRouteStore`` cache.
    ///
    /// Called once on app launch. Planned routes are stored as JSON files
    /// and loaded into memory for display in the Routes tab.
    private func initializePlannedRouteStore() {
        PlannedRouteStore.shared.loadAll()
    }

    /// Checks for a recoverable track from a previous session that was interrupted.
    ///
    /// If a recovery file exists (from a crash, battery death, or system termination),
    /// loads metadata to build a descriptive alert, then presents it to the user
    /// offering to recover and save the track.
    private func checkForTrackRecovery() {
        guard TrackRecoveryManager.hasRecoverableTrack() else { return }

        // Load metadata for a descriptive alert message
        if let recovery = TrackRecoveryManager.loadRecoveryState() {
            let distance = String(format: "%.1f", recovery.metadata.totalDistance / 1000)
            let pointCount = recovery.trackPoints.count
            let formatter = DateFormatter()
            formatter.dateStyle = .short
            formatter.timeStyle = .short
            let dateStr = formatter.string(from: recovery.metadata.trackingStartDate)

            if recovery.metadata.routeAlreadySaved {
                // Route was already emergency-saved to RouteStore — just clean up
                Self.logger.info("Recovery state found but route was already saved — clearing")
                TrackRecoveryManager.clearRecoveryState()
                return
            }

            recoveryDescription = "A track from \(dateStr) (\(distance) km, \(pointCount) points) was found. Would you like to recover and save it?"
        } else {
            recoveryDescription = "A previously recorded track was found but could not be fully loaded. Would you like to try recovering it?"
        }

        showTrackRecoveryAlert = true
        Self.logger.info("Found recoverable track from previous session")
    }

    /// Recovers a saved track and stores it as a completed ``SavedRoute``.
    ///
    /// Loads the track points and metadata from the recovery files, creates a
    /// ``SavedRoute``, inserts it into ``RouteStore``, and queues it for transfer
    /// to the iPhone. Recovery files are only cleared after a confirmed successful save.
    /// On failure, files are preserved and the user is shown an error alert.
    private func recoverAndSaveTrack() {
        guard let recovery = TrackRecoveryManager.loadRecoveryState() else {
            // Do NOT clear recovery state on load failure — the data might be
            // recoverable after an app update or device restart
            Self.logger.error("Failed to load recovery state — files preserved for future attempt")
            recoveryErrorMessage = "Could not read the recovery data. The files have been preserved — please try again after restarting the app."
            showRecoveryError = true
            return
        }

        // If route was already emergency-saved (e.g., from low-battery handler),
        // just clear recovery state without creating a duplicate
        if recovery.metadata.routeAlreadySaved {
            TrackRecoveryManager.clearRecoveryState()
            Self.logger.info("Recovery state already had route saved — cleared without duplicate")
            return
        }

        let saved = TrackRecoveryManager.emergencySaveAsRoute(
            trackPoints: recovery.trackPoints,
            totalDistance: recovery.metadata.totalDistance,
            elevationGain: recovery.metadata.elevationGain,
            elevationLoss: recovery.metadata.elevationLoss,
            regionId: recovery.metadata.regionId,
            averageHeartRate: nil,
            connectivityManager: connectivityManager
        )

        if saved {
            TrackRecoveryManager.clearRecoveryState()
            Self.logger.info("Recovered and saved track from previous session")
        } else {
            // Route save failed — preserve recovery files as fallback
            Self.logger.error("Emergency save failed during recovery — files preserved")
            recoveryErrorMessage = "Could not save the recovered track. The recovery files have been preserved — please try again."
            showRecoveryError = true
        }
    }
}

// MARK: - Watch Connectivity Receiver

/// Receives files and messages from the iOS companion app via WatchConnectivity.
///
/// This singleton handles:
/// - Receiving MBTiles map databases transferred from the iPhone
/// - Receiving GPX route files
/// - Processing application context updates (available regions list)
/// - Persisting received region metadata as JSON in the Documents directory
///
/// ## File storage layout on watch
/// ```
/// Documents/
///   regions_metadata.json       ← JSON array of RegionMetadata
///   regions/
///     <uuid>.mbtiles            ← SQLite MBTiles databases
///   routes/
///     <name>.gpx                ← GPX route files
/// ```
final class WatchConnectivityReceiver: NSObject, ObservableObject {
    /// Shared singleton instance injected as an environment object.
    static let shared = WatchConnectivityReceiver()

    /// All regions available on the watch (locally saved + known from phone).
    @Published var availableRegions: [RegionMetadata] = []

    /// Whether a file transfer from the iPhone is currently in progress.
    @Published var isReceivingFile = false

    /// The name of the most recently received region (for UI feedback).
    @Published var lastReceivedRegion: String?

    /// Why the region list could not be read (#125). Set by the last read that failed;
    /// cleared by the next read or change that reads the list.
    ///
    /// While the file stays unreadable, a region sent from the iPhone is not added to the
    /// stored list and no region can be renamed, because each change reads the file again
    /// first. That is why an unreadable list is never written over.
    @Published private(set) var regionListError: String?

    /// Why the region list could not be written, from the last write that failed; `nil`
    /// once a change is saved. A change refused because the list cannot be read is
    /// reported in ``regionListError``.
    @Published private(set) var regionSaveError: String?

    /// The active WatchConnectivity session, or `nil` if not supported.
    private var session: WCSession?

    /// Private initializer enforcing singleton pattern. Sets up and activates the WCSession.
    private override init() {
        super.init()
        setupSession()
    }

    /// Configures and activates the WatchConnectivity session with this receiver as delegate.
    private func setupSession() {
        guard WCSession.isSupported() else { return }

        session = WCSession.default
        session?.delegate = self
        session?.activate()
    }

    /// Sends a message to the iOS app requesting the list of available regions.
    ///
    /// The iOS app responds by updating the application context with region metadata.
    /// Requires the watch to be reachable (iOS app in foreground).
    func requestRegionsFromPhone() {
        guard let session = session, session.isReachable else { return }

        session.sendMessage(["action": "requestRegions"], replyHandler: nil) { error in
            print("Error requesting regions: \(error.localizedDescription)")
        }
    }

    // MARK: - On-Demand Tile Request

    /// Whether a tile download request to the phone is currently pending.
    @Published var isTileRequestPending = false

    /// Timestamp of the last tile request, used for rate limiting.
    private var lastTileRequestTime: Date?

    /// Minimum interval between tile requests (10 minutes).
    private static let tileRequestCooldownSec: TimeInterval = 600

    /// Sends a message to the iPhone requesting map tiles for the given location.
    ///
    /// The iPhone will download tiles for zoom levels 12-15 around the coordinate,
    /// package them as MBTiles, and transfer the file back via the standard region
    /// transfer mechanism. Rate-limited to one request per 10 minutes.
    ///
    /// - Parameters:
    ///   - coordinate: The center coordinate to download tiles for.
    ///   - radiusKm: The radius in kilometers (clamped to 10km on the phone side).
    func requestTilesFromPhone(coordinate: CLLocationCoordinate2D, radiusKm: Double = 5.0) {
        guard let session = session, session.isReachable else { return }

        // Rate limit: one request per cooldown period
        if let last = lastTileRequestTime,
           Date().timeIntervalSince(last) < Self.tileRequestCooldownSec {
            print("Tile request rate limited — try again later")
            return
        }

        guard canListReceivedRegion() else { return }

        lastTileRequestTime = Date()
        DispatchQueue.main.async { self.isTileRequestPending = true }

        session.sendMessage([
            "action": "requestTilesForLocation",
            "lat": coordinate.latitude,
            "lon": coordinate.longitude,
            "radiusKm": radiusKm
        ], replyHandler: { response in
            // "downloading" means tiles will arrive via file transfer
            self.stopWaitingIfRefused(response)
        }, errorHandler: { error in
            print("Error requesting tiles: \(error.localizedDescription)")
            DispatchQueue.main.async { self.isTileRequestPending = false }
        })
    }

    /// Whether a region sent by the iPhone could be added to the watch's region list.
    ///
    /// The requests to the iPhone check this first. While the list cannot be read, a
    /// received region is not listed and its map file is left unlisted on the watch, so
    /// asking for one would only use battery and storage.
    ///
    /// - Returns: `false` when the list cannot be read; ``regionListError`` then says why.
    private func canListReceivedRegion() -> Bool {
        do {
            let _: [RegionMetadata] = try RegionListFile.load(from: regionListURL)
            return true
        } catch {
            publishRegionListError(error.localizedDescription)
            return false
        }
    }

    /// Stops waiting for tiles when the iPhone answered a request with `"error"`.
    ///
    /// No file follows such an answer (for example when the iPhone cannot read its own
    /// region list), so the map must not keep showing that tiles are on their way.
    ///
    /// - Parameter response: The iPhone's reply to a region or tile request.
    private func stopWaitingIfRefused(_ response: [String: Any]) {
        guard response["status"] as? String == "error" else { return }
        print("iPhone refused the request: \(response["reason"] as? String ?? "no reason given")")
        DispatchQueue.main.async { self.isTileRequestPending = false }
    }

    /// Asks the iPhone for an existing downloaded region covering the given coordinate.
    ///
    /// The phone searches its downloaded regions and transfers the largest one whose
    /// bounding box contains the coordinate. If no existing region covers the location,
    /// the phone automatically falls back to downloading new tiles on demand.
    ///
    /// Rate-limited to one request per ``tileRequestCooldownSec`` (shared with
    /// ``requestTilesFromPhone(coordinate:radiusKm:)``).
    ///
    /// - Parameter coordinate: The GPS coordinate to find a matching region for.
    func requestRegionFromPhone(coordinate: CLLocationCoordinate2D) {
        guard let session = session, session.isReachable else { return }

        // Share rate limit with tile requests
        if let last = lastTileRequestTime,
           Date().timeIntervalSince(last) < Self.tileRequestCooldownSec {
            print("Region request rate limited — try again later")
            return
        }

        guard canListReceivedRegion() else { return }

        lastTileRequestTime = Date()
        DispatchQueue.main.async { self.isTileRequestPending = true }

        session.sendMessage([
            "action": "requestRegionForLocation",
            "lat": coordinate.latitude,
            "lon": coordinate.longitude
        ], replyHandler: { response in
            let status = response["status"] as? String ?? "unknown"
            print("Region request reply: \(status)")
            // Both "transferring" and "downloading" mean a file is on its way;
            // isTileRequestPending will be cleared when the file arrives.
            self.stopWaitingIfRefused(response)
        }, errorHandler: { error in
            print("Error requesting region: \(error.localizedDescription)")
            DispatchQueue.main.async { self.isTileRequestPending = false }
        })
    }

    // MARK: - Waypoint Sync

    /// Sends a waypoint to the iPhone via `transferUserInfo`.
    ///
    /// Uses queued delivery (`transferUserInfo`) which is reliable even when
    /// the iPhone app is not running. The waypoint is encoded as a dictionary
    /// with a `"type": "waypoint"` key for routing on the receiving side.
    ///
    /// - Parameter waypoint: The ``Waypoint`` to sync to the iPhone.
    func syncWaypointToPhone(_ waypoint: Waypoint) {
        guard let session = session, session.activationState == .activated else {
            print("WCSession not activated, cannot sync waypoint")
            return
        }

        var userInfo = waypoint.toDictionary()
        userInfo["type"] = "waypoint"
        session.transferUserInfo(userInfo)
        print("Queued waypoint sync to iPhone: \(waypoint.id.uuidString)")
    }

    // MARK: - Health Data Relay

    /// Sends a live health data update to the paired iPhone via `WCSession.sendMessage()`.
    ///
    /// Called periodically when the watch is recording a workout and the iPhone app
    /// is reachable. The iPhone's ``WatchConnectivityManager`` receives the message
    /// and forwards it to ``WatchHealthRelay`` for display in the navigation UI.
    ///
    /// Uses live messaging (not `transferUserInfo`) because health data is transient
    /// and should not be queued — stale readings are not useful.
    ///
    /// - Parameters:
    ///   - heartRate: Current heart rate in BPM, or `nil` if unavailable.
    ///   - spO2: Current blood oxygen saturation as a fraction (0.0-1.0), or `nil`.
    ///   - uvIndex: Current UV index value (0-11+), or `nil`.
    func sendHealthUpdate(heartRate: Double?, spO2: Double?, uvIndex: Int?) {
        guard let session = session, session.isReachable else { return }

        var message: [String: Any] = ["action": "healthUpdate"]
        if let hr = heartRate {
            message["heartRate"] = hr
        }
        if let spo2 = spO2 {
            message["spO2"] = spo2
        }
        if let uv = uvIndex {
            message["uvIndex"] = uv
        }

        session.sendMessage(message, replyHandler: nil) { error in
            // Non-fatal: iPhone may not be reachable
            print("Health relay send error: \(error.localizedDescription)")
        }
    }

    /// Notifies the iPhone that the watch workout has ended.
    ///
    /// The iPhone clears any displayed health data when it receives this message.
    func sendHealthStopped() {
        guard let session = session, session.isReachable else { return }

        session.sendMessage(["action": "healthStopped"], replyHandler: nil) { error in
            print("Health stopped send error: \(error.localizedDescription)")
        }
    }

    // MARK: - Route Transfer

    /// Transfers a saved route file to the iPhone via `WCSession.transferFile()`.
    ///
    /// The file is a JSON-encoded ``SavedRoute`` (including compressed track data).
    /// The iPhone's ``WatchConnectivityManager`` handles reception by checking for
    /// `type: "savedRoute"` in the metadata.
    ///
    /// - Parameters:
    ///   - fileURL: Local file URL of the JSON-encoded route data.
    ///   - routeId: The UUID of the route being transferred.
    func transferRouteToPhone(fileURL: URL, routeId: UUID) {
        guard let session = session, session.activationState == .activated else {
            print("WCSession not activated, cannot transfer route")
            return
        }

        let metadata: [String: Any] = [
            "type": "savedRoute",
            "routeId": routeId.uuidString
        ]

        session.transferFile(fileURL, metadata: metadata)
        print("Queued route transfer to iPhone: \(routeId.uuidString)")
    }

    /// Sends a partial in-progress route to the phone for live sync during recording.
    ///
    /// Only sends if the iPhone is currently reachable (app running in foreground).
    /// Uses the same `savedRoute` transfer type so the iPhone's ``RouteStore``
    /// can upsert (replace existing partial route with same UUID on each sync).
    ///
    /// - Parameter route: The ``SavedRoute`` representing the current recording state.
    func syncLiveRoute(_ route: SavedRoute) {
        guard let session = session, session.isReachable else { return }

        let encoder = JSONEncoder()
        encoder.dateEncodingStrategy = .iso8601

        guard let jsonData = try? encoder.encode(route) else {
            print("Failed to encode live route for sync")
            return
        }

        let tempDir = FileManager.default.temporaryDirectory
        let tempFile = tempDir.appendingPathComponent("\(route.id.uuidString).livesync")

        do {
            try jsonData.write(to: tempFile)
        } catch {
            print("Failed to write temp file for live sync: \(error.localizedDescription)")
            return
        }

        let metadata: [String: Any] = [
            "type": "savedRoute",
            "routeId": route.id.uuidString,
            "isLiveSync": "true"
        ]

        session.transferFile(tempFile, metadata: metadata)
        print("Sent live route sync to iPhone: \(route.id.uuidString) (\(route.trackData.count) bytes)")
    }
}

extension WatchConnectivityReceiver: WCSessionDelegate {
    /// Called when the WCSession activation completes on the watch.
    ///
    /// Processes any application context that was received while the app wasn't running.
    func session(_ session: WCSession, activationDidCompleteWith activationState: WCSessionActivationState, error: Error?) {
        if let error = error {
            print("WCSession activation error: \(error.localizedDescription)")
        } else {
            // Process any application context sent while the app wasn't running
            let context = session.receivedApplicationContext
            if !context.isEmpty {
                self.session(session, didReceiveApplicationContext: context)
            }
        }
    }

    // MARK: - File Receiving

    /// Called when a file transfer from the iOS app completes.
    ///
    /// Routes the file to the appropriate handler based on the `type` field in metadata:
    /// - `"mbtiles"`: Saves the MBTiles database and updates region metadata
    /// - `"gpx"`: Saves the GPX route file
    func session(_ session: WCSession, didReceive file: WCSessionFile) {
        DispatchQueue.main.async {
            self.isReceivingFile = true
        }

        defer {
            DispatchQueue.main.async {
                self.isReceivingFile = false
            }
        }

        guard let metadata = file.metadata else {
            print("Received file without metadata")
            return
        }

        let fileType = metadata["type"] as? String ?? "unknown"

        switch fileType {
        case "mbtiles":
            handleReceivedMBTiles(file: file, metadata: metadata)
        case "gpx":
            handleReceivedGPX(file: file, metadata: metadata)
        case "routingdb":
            handleReceivedRoutingDB(file: file, metadata: metadata)
        case "plannedRoute":
            handleReceivedPlannedRoute(file: file, metadata: metadata)
        default:
            print("Unknown file type: \(fileType)")
        }
    }

    /// Processes a received MBTiles file from the iOS companion app.
    ///
    /// Moves the file to the `Documents/regions/` directory, creates a ``RegionMetadata``
    /// object from the transfer metadata, and persists it to the JSON metadata file.
    ///
    /// If the region list cannot be read or saved, the map file stays in `regions/`, the
    /// region is not added to ``availableRegions`` and no `.regionFileReceived` is posted.
    ///
    /// - Parameters:
    ///   - file: The received WCSession file containing the MBTiles database.
    ///   - metadata: The transfer metadata dictionary with region details.
    private func handleReceivedMBTiles(file: WCSessionFile, metadata: [String: Any]) {
        guard let regionIdString = metadata["regionId"] as? String,
              let regionId = UUID(uuidString: regionIdString),
              let name = metadata["name"] as? String,
              let minZoom = metadata["minZoom"] as? Int,
              let maxZoom = metadata["maxZoom"] as? Int,
              let tileCount = metadata["tileCount"] as? Int,
              let north = metadata["north"] as? Double,
              let south = metadata["south"] as? Double,
              let east = metadata["east"] as? Double,
              let west = metadata["west"] as? Double else {
            print("Invalid MBTiles metadata")
            return
        }

        // Move file to documents directory
        let documentsDir = FileManager.default.urls(for: .documentDirectory, in: .userDomainMask).first!
        let regionsDir = documentsDir.appendingPathComponent("regions", isDirectory: true)

        do {
            try FileManager.default.createDirectory(at: regionsDir, withIntermediateDirectories: true)

            let destinationURL = regionsDir.appendingPathComponent("\(regionId.uuidString).mbtiles")

            // Remove existing file if present
            if FileManager.default.fileExists(atPath: destinationURL.path) {
                try FileManager.default.removeItem(at: destinationURL)
            }

            try FileManager.default.moveItem(at: file.fileURL, to: destinationURL)

            // Create metadata object (preserve hasRoutingData from transfer metadata)
            let hasRoutingData = metadata["hasRoutingData"] as? Bool ?? false
            let regionMetadata = RegionMetadata(
                id: regionId,
                name: name,
                boundingBox: BoundingBox(north: north, south: south, east: east, west: west),
                minZoom: minZoom,
                maxZoom: maxZoom,
                tileCount: tileCount,
                hasRoutingData: hasRoutingData
            )

            // Save metadata
            try saveRegionMetadata(regionMetadata)

            DispatchQueue.main.async {
                // The phone sends a region again once it has the tiles that were missing
                Self.replaceOrAppend(regionMetadata, in: &self.availableRegions)
                self.lastReceivedRegion = name
                // Clear tile request pending state if this was a requested download
                self.isTileRequestPending = false
                // Notify MapView so it can auto-load the new region
                NotificationCenter.default.post(
                    name: .regionFileReceived,
                    object: nil,
                    userInfo: ["regionMetadata": regionMetadata]
                )
            }

            print("Successfully received and saved region: \(name)")

        } catch {
            print("Error saving received MBTiles: \(error.localizedDescription)")
            // The transfer has ended, so the map stops waiting for the requested tiles.
            DispatchQueue.main.async { self.isTileRequestPending = false }
        }
    }

    /// Processes a received GPX route file from the iOS companion app.
    ///
    /// Moves the file to the `Documents/routes/` directory.
    ///
    /// - Parameters:
    ///   - file: The received WCSession file containing GPX data.
    ///   - metadata: The transfer metadata dictionary with the route name.
    private func handleReceivedGPX(file: WCSessionFile, metadata: [String: Any]) {
        guard let name = metadata["name"] as? String else {
            print("Invalid GPX metadata")
            return
        }

        let documentsDir = FileManager.default.urls(for: .documentDirectory, in: .userDomainMask).first!
        let routesDir = documentsDir.appendingPathComponent("routes", isDirectory: true)

        do {
            try FileManager.default.createDirectory(at: routesDir, withIntermediateDirectories: true)

            let destinationURL = routesDir.appendingPathComponent("\(name).gpx")

            if FileManager.default.fileExists(atPath: destinationURL.path) {
                try FileManager.default.removeItem(at: destinationURL)
            }

            try FileManager.default.moveItem(at: file.fileURL, to: destinationURL)

            print("Successfully received GPX route: \(name)")

        } catch {
            print("Error saving received GPX: \(error.localizedDescription)")
        }
    }

    /// Processes a received routing database file from the iOS companion app.
    ///
    /// Moves the file to `Documents/regions/<uuid>.routing.db` alongside the
    /// corresponding MBTiles file. The region's metadata is updated to reflect
    /// that routing data is now available.
    ///
    /// If the region list cannot be read or saved, the file stays in `regions/` and the
    /// region is not marked as having routing data; the Regions list shows why.
    ///
    /// - Parameters:
    ///   - file: The received WCSession file containing the routing database.
    ///   - metadata: The transfer metadata dictionary with the region ID and name.
    private func handleReceivedRoutingDB(file: WCSessionFile, metadata: [String: Any]) {
        guard let regionIdString = metadata["regionId"] as? String,
              let regionId = UUID(uuidString: regionIdString),
              let name = metadata["name"] as? String else {
            print("Invalid routing database metadata")
            return
        }

        let documentsDir = FileManager.default.urls(for: .documentDirectory, in: .userDomainMask).first!
        let regionsDir = documentsDir.appendingPathComponent("regions", isDirectory: true)

        do {
            try FileManager.default.createDirectory(at: regionsDir, withIntermediateDirectories: true)

            let destinationURL = regionsDir.appendingPathComponent("\(regionId.uuidString).routing.db")

            if FileManager.default.fileExists(atPath: destinationURL.path) {
                try FileManager.default.removeItem(at: destinationURL)
            }

            try FileManager.default.moveItem(at: file.fileURL, to: destinationURL)

            // Update existing region metadata to reflect routing data availability. The
            // stored region is changed, so a rename made since it was last read is kept.
            var marked: RegionMetadata?
            try updateRegionList { all in
                guard let index = all.firstIndex(where: { $0.id == regionId }) else { return }
                let existing = all[index]
                all[index] = RegionMetadata(
                    id: existing.id,
                    name: existing.name,
                    boundingBox: existing.boundingBox,
                    minZoom: existing.minZoom,
                    maxZoom: existing.maxZoom,
                    tileCount: existing.tileCount,
                    hasRoutingData: true
                )
                marked = all[index]
            }
            if let updated = marked {
                // Update the in-memory @Published array so UI reflects the change
                DispatchQueue.main.async {
                    if let regionIndex = self.availableRegions.firstIndex(where: { $0.id == regionId }) {
                        self.availableRegions[regionIndex] = updated
                    }
                }
            } else {
                print("Routing DB received for unknown region \(regionId) — MBTiles may not have arrived yet")
            }

            print("Successfully received routing database for region: \(name)")

        } catch {
            print("Error saving received routing database: \(error.localizedDescription)")
        }
    }

    /// Processes a received planned route JSON file from the iOS companion app.
    ///
    /// Decodes the ``PlannedRoute`` from the received JSON file and saves it
    /// to the local ``PlannedRouteStore``. Posts a notification so the UI
    /// can refresh the planned routes list.
    ///
    /// - Parameters:
    ///   - file: The received WCSession file containing JSON-encoded ``PlannedRoute``.
    ///   - metadata: The transfer metadata dictionary with route ID and name.
    private func handleReceivedPlannedRoute(file: WCSessionFile, metadata: [String: Any]) {
        let name = metadata["name"] as? String ?? "Unknown Route"

        do {
            let data = try Data(contentsOf: file.fileURL)

            let decoder = JSONDecoder()
            decoder.dateDecodingStrategy = .iso8601
            let route = try decoder.decode(PlannedRoute.self, from: data)

            try PlannedRouteStore.shared.save(route)

            DispatchQueue.main.async {
                NotificationCenter.default.post(name: .plannedRouteSyncReceived, object: nil)
            }

            print("Successfully received planned route: \(name)")

        } catch {
            print("Error processing received planned route: \(error.localizedDescription)")
        }
    }

    /// The JSON file that lists the regions stored on the watch.
    private var regionListURL: URL {
        FileManager.default.urls(for: .documentDirectory, in: .userDomainMask).first!
            .appendingPathComponent(RegionListFile.fileName)
    }

    /// Publishes ``regionListError`` on the main thread. Always queued, because `MapView`
    /// reads the list while SwiftUI builds its body; and only when the value changes, or
    /// each redraw would publish again and cause the next.
    ///
    /// - Parameter message: Why the list cannot be read, or `nil` when it reads.
    private func publishRegionListError(_ message: String?) {
        DispatchQueue.main.async {
            if self.regionListError != message {
                self.regionListError = message
            }
        }
    }

    /// Persists a ``RegionMetadata`` object to the JSON metadata file.
    ///
    /// If a region with the same ID already exists, it is replaced and keeps its place: the
    /// map opens the first region. The full metadata array is then re-encoded and written to
    /// disk.
    ///
    /// - Parameter metadata: The ``RegionMetadata`` to save.
    /// - Throws: As ``updateRegionList(_:)``.
    private func saveRegionMetadata(_ metadata: RegionMetadata) throws {
        try updateRegionList { Self.replaceOrAppend(metadata, in: &$0) }
    }

    /// Puts a region in the place of the one with the same ID, or at the end if there is none.
    ///
    /// - Parameters:
    ///   - metadata: The region.
    ///   - regions: The list to change.
    private static func replaceOrAppend(_ metadata: RegionMetadata, in regions: inout [RegionMetadata]) {
        if let index = regions.firstIndex(where: { $0.id == metadata.id }) {
            regions[index] = metadata
        } else {
            regions.append(metadata)
        }
    }

    /// Reads the stored region list, applies `change` and writes it.
    ///
    /// - Parameter change: Edits the stored regions in place.
    /// - Throws: ``RegionListError`` when the stored list cannot be read or the new one
    ///   cannot be written. The stored list is then unchanged, and the reason is published
    ///   in ``regionListError`` or ``regionSaveError``.
    private func updateRegionList(_ change: (inout [RegionMetadata]) -> Void) throws {
        do {
            try RegionListFile.update(at: regionListURL, change)
            publishRegionListError(nil)
            DispatchQueue.main.async { self.regionSaveError = nil }
        } catch {
            if case RegionListError.unreadable = error {
                publishRegionListError(error.localizedDescription)
            } else {
                DispatchQueue.main.async { self.regionSaveError = error.localizedDescription }
            }
            throw error
        }
    }

    /// Renames a region in the local metadata store and updates the in-memory list.
    ///
    /// Changes only the name of the stored region, writes the list back, and refreshes
    /// ``availableRegions``. If the list cannot be read or saved, the name stays as it
    /// was and the Regions list shows why. A region that is not on the watch's stored
    /// list is left alone.
    ///
    /// - Parameters:
    ///   - regionId: The UUID of the region to rename.
    ///   - newName: The new name for the region.
    func renameRegion(_ regionId: UUID, to newName: String) {
        var renamed: RegionMetadata?
        do {
            // The name changes on the stored region, so a change made since it was last
            // read (routing data arriving from the iPhone) is kept
            try updateRegionList { all in
                guard let index = all.firstIndex(where: { $0.id == regionId }) else { return }
                all[index].name = newName
                renamed = all[index]
            }
        } catch {
            // Logged and published by updateRegionList
            return
        }
        guard let updated = renamed else { return }
        DispatchQueue.main.async {
            if let idx = self.availableRegions.firstIndex(where: { $0.id == regionId }) {
                self.availableRegions[idx] = updated
            }
        }
    }

    /// Loads all saved region metadata from the JSON file on disk.
    ///
    /// - Returns: An array of ``RegionMetadata`` objects. Empty if the file doesn't
    ///   exist, and also if it cannot be read; ``regionListError`` then says why, so
    ///   the Regions list can tell "unreadable" from "no maps".
    func loadAllRegionMetadata() -> [RegionMetadata] {
        do {
            let metadata: [RegionMetadata] = try RegionListFile.load(from: regionListURL)
            publishRegionListError(nil)
            return metadata
        } catch {
            publishRegionListError(error.localizedDescription)
            return []
        }
    }

    // MARK: - User Info (Waypoint Sync)

    /// Called when the iPhone sends userInfo (used for waypoint sync).
    ///
    /// Checks for `"type": "waypoint"` and decodes the waypoint dictionary.
    /// Inserts the waypoint into the local ``WaypointStore`` with its thumbnail
    /// data if provided.
    func session(_ session: WCSession, didReceiveUserInfo userInfo: [String: Any] = [:]) {
        guard let type = userInfo["type"] as? String, type == "waypoint" else {
            print("Received unknown userInfo type")
            return
        }

        guard let waypoint = Waypoint.fromDictionary(userInfo) else {
            print("Failed to decode waypoint from userInfo")
            return
        }

        // Extract thumbnail data if present
        let thumbnailData = userInfo["thumbnailData"] as? Data

        do {
            try WaypointStore.shared.insert(waypoint, photo: nil, thumbnail: thumbnailData)
            print("Received and saved waypoint from iPhone: \(waypoint.id.uuidString)")
            DispatchQueue.main.async {
                NotificationCenter.default.post(name: .waypointSyncReceived, object: nil)
            }
        } catch {
            print("Error saving received waypoint: \(error.localizedDescription)")
        }
    }

    // MARK: - Application Context

    /// Processes an application context update from the iOS app.
    ///
    /// The context contains an `"availableRegions"` key with an array of region
    /// dictionaries. This is merged with locally saved regions: local regions take
    /// priority, and any new regions from the phone are appended.
    func session(_ session: WCSession, didReceiveApplicationContext applicationContext: [String: Any]) {
        print("Received application context update")

        guard let regionDicts = applicationContext["availableRegions"] as? [[String: Any]] else { return }

        var phoneRegions: [RegionMetadata] = []
        for dict in regionDicts {
            guard let idString = dict["regionId"] as? String,
                  let id = UUID(uuidString: idString),
                  let name = dict["name"] as? String,
                  let minZoom = dict["minZoom"] as? Int,
                  let maxZoom = dict["maxZoom"] as? Int,
                  let tileCount = dict["tileCount"] as? Int,
                  let north = dict["north"] as? Double,
                  let south = dict["south"] as? Double,
                  let east = dict["east"] as? Double,
                  let west = dict["west"] as? Double else {
                continue
            }

            let hasRoutingData = dict["hasRoutingData"] as? Bool ?? false
            phoneRegions.append(RegionMetadata(
                id: id,
                name: name,
                boundingBox: BoundingBox(north: north, south: south, east: east, west: west),
                minZoom: minZoom,
                maxZoom: maxZoom,
                tileCount: tileCount,
                hasRoutingData: hasRoutingData
            ))
        }

        DispatchQueue.main.async {
            // Merge: keep local regions, add any from phone we don't have locally yet
            let localRegions = self.loadAllRegionMetadata()
            let localIds = Set(localRegions.map { $0.id })
            let newFromPhone = phoneRegions.filter { !localIds.contains($0.id) }
            self.availableRegions = localRegions + newFromPhone
        }
    }
}
