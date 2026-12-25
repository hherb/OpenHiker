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
import MultipeerConnectivity
import Combine

/// Manages peer-to-peer transfer of map regions between macOS and iOS via MultipeerConnectivity.
///
/// On **macOS** the service acts as an advertiser/sender: it makes itself discoverable on the
/// local network and sends MBTiles files (and optional routing databases) to a connected iPhone.
///
/// On **iOS** the service acts as a browser/receiver: it discovers a nearby Mac, connects,
/// receives the region files, and saves them into ``RegionStorage``.
///
/// ## Transfer Protocol
/// 1. Mac advertises with service type `"openhiker-xfer"`.
/// 2. iPhone browses, discovers the Mac, and sends an invitation.
/// 3. Mac auto-accepts the invitation and a session is established.
/// 4. Mac sends three resources in order:
///    - `manifest:<uuid>` — a JSON-encoded ``Region`` manifest
///    - `mbtiles:<uuid>` — the MBTiles database file
///    - `routing:<uuid>` — the routing graph database (only if `hasRoutingData`)
/// 5. iPhone receives each resource, copies it to the regions directory, and saves the metadata.
///
/// ## Thread Safety
/// All `@Published` properties are updated on the main thread. The MPC delegate callbacks
/// are dispatched to `DispatchQueue.main` before mutating state.
class PeerTransferService: NSObject, ObservableObject, @unchecked Sendable {

    // MARK: - Constants

    /// Bonjour service type for region transfer (max 15 chars, lowercase + hyphens).
    static let serviceType = "openhiker-xfer"

    /// Timeout in seconds for peer invitations.
    static let invitationTimeout: TimeInterval = 60

    // MARK: - Transfer Role

    /// The role this device is playing in the current transfer session.
    enum TransferRole {
        /// This device is advertising and will send a region when a peer connects.
        case sender
        /// This device is browsing and will receive a region from a connected peer.
        case receiver
    }

    // MARK: - Transfer State

    /// The possible states of a region transfer.
    enum TransferState: Equatable {
        /// Idle — no transfer in progress.
        case idle
        /// Waiting for a peer to connect.
        case waitingForPeer
        /// A peer has connected and is ready to send/receive.
        case connected
        /// Sending/receiving the manifest file.
        case sendingManifest
        /// Sending/receiving the MBTiles file.
        case sendingMBTiles
        /// Sending/receiving the routing database.
        case sendingRouting
        /// Sending/receiving saved routes (recorded hikes).
        case sendingSavedRoutes
        /// Sending/receiving planned routes.
        case sendingPlannedRoutes
        /// Sending/receiving waypoints.
        case sendingWaypoints
        /// Transfer completed successfully.
        case completed
        /// Transfer failed with an error message.
        case failed(String)

        /// Human-readable description for display in the UI.
        var description: String {
            switch self {
            case .idle: return "Ready"
            case .waitingForPeer: return "Waiting for connection…"
            case .connected: return "Connected"
            case .sendingManifest: return "Sending manifest…"
            case .sendingMBTiles: return "Sending map tiles…"
            case .sendingRouting: return "Sending routing data…"
            case .sendingSavedRoutes: return "Sending recorded hikes…"
            case .sendingPlannedRoutes: return "Sending planned routes…"
            case .sendingWaypoints: return "Sending waypoints…"
            case .completed: return "Transfer complete"
            case .failed(let msg): return "Failed: \(msg)"
            }
        }
    }

    // MARK: - Published State

    /// Current state of the transfer.
    @Published var transferState: TransferState = .idle

    /// Peers discovered by the browser (iOS side).
    @Published var discoveredPeers: [MCPeerID] = []

    /// Currently connected peers.
    @Published var connectedPeers: [MCPeerID] = []

    /// Transfer progress as a fraction from 0.0 to 1.0.
    @Published var progress: Double = 0

    /// Warning message shown when a VPN is detected that may interfere with peer discovery.
    @Published var vpnWarning: String?

    // MARK: - Private Properties

    /// The local peer identity, derived from the device name.
    private let myPeerID: MCPeerID

    /// The active MPC session. Recreated for each new transfer to avoid stale state.
    private var session: MCSession!

    /// Advertiser for the macOS sender side.
    private var advertiser: MCNearbyServiceAdvertiser?

    /// Browser for the iOS receiver side.
    private var browser: MCNearbyServiceBrowser?

    /// KVO observation token for tracking resource transfer progress.
    private var progressObservation: NSKeyValueObservation?

    /// The region currently being sent (macOS side).
    private var regionToSend: Region?

    /// Temporary storage for received manifest data (iOS side).
    private var receivedManifest: Region?

    /// Why the transfer being received has failed; `nil` while it is going well.
    ///
    /// The sender does not know and keeps sending. While this is set, the resources that
    /// follow are dropped and `done:` ends as failed, not completed. The next `manifest:`
    /// clears it.
    private var receiveFailure: String?

    /// Whether an invitation is currently pending (prevents duplicate invitations).
    private var isInviting = false

    /// The current role for this transfer session (sender or receiver).
    private var currentRole: TransferRole?

    // MARK: - Singleton

    /// Shared singleton instance.
    static let shared = PeerTransferService()

    // MARK: - Initialization

    /// Creates a new peer transfer service with a local peer identity.
    override init() {
        #if os(macOS)
        self.myPeerID = MCPeerID(displayName: Host.current().localizedName ?? "Mac")
        #else
        self.myPeerID = MCPeerID(displayName: UIDevice.current.name)
        #endif

        super.init()
        createSession()
    }

    /// Creates a fresh MCSession instance, replacing any existing one.
    ///
    /// MCSession objects can become unreliable after `disconnect()`, so we create
    /// a new session for each transfer cycle instead of reusing a stale one.
    private func createSession() {
        session?.disconnect()
        session = MCSession(
            peer: myPeerID,
            securityIdentity: nil,
            encryptionPreference: .optional
        )
        session.delegate = self
    }

    // MARK: - VPN Detection

    /// Checks whether any VPN tunnel interfaces are active on this device.
    ///
    /// VPNs can interfere with MultipeerConnectivity by routing local network traffic
    /// through the tunnel, preventing AWDL and Bonjour discovery from working.
    /// This method inspects the system's network interfaces for common VPN interface
    /// name prefixes (`utun`, `ipsec`, `ppp`, `tap`, `tun`).
    ///
    /// - Returns: `true` if a VPN tunnel interface is detected.
    static func isVPNActive() -> Bool {
        var ifaddr: UnsafeMutablePointer<ifaddrs>?
        guard getifaddrs(&ifaddr) == 0, let firstAddr = ifaddr else {
            return false
        }
        defer { freeifaddrs(ifaddr) }

        let vpnPrefixes = ["utun", "ipsec", "ppp", "tap", "tun"]
        var current: UnsafeMutablePointer<ifaddrs>? = firstAddr
        while let addr = current {
            let name = String(cString: addr.pointee.ifa_name)
            if vpnPrefixes.contains(where: { name.hasPrefix($0) }) {
                // utun0 exists on all Apple devices (for system services), skip it
                if name == "utun0" {
                    current = addr.pointee.ifa_next
                    continue
                }
                return true
            }
            current = addr.pointee.ifa_next
        }
        return false
    }

    /// Checks for active VPN and updates the ``vpnWarning`` property.
    private func checkForVPN() {
        if Self.isVPNActive() {
            vpnWarning = "A VPN appears to be active. This may prevent peer-to-peer connections. Consider disabling your VPN if the connection fails."
            print("PeerTransferService: VPN detected — warning user")
        } else {
            vpnWarning = nil
        }
    }

    // MARK: - Advertiser (macOS Sender)

    /// Starts advertising this device as available for region transfer.
    ///
    /// Called on macOS when the user initiates "Send to iPhone" for a region.
    /// The service advertises using Bonjour so that nearby iOS devices can discover it.
    ///
    /// - Parameter region: The ``Region`` to send once a peer connects.
    func startAdvertising(region: Region) {
        // Create a fresh session to avoid stale state from previous transfers
        stopAdvertising()
        createSession()

        currentRole = .sender
        regionToSend = region
        transferState = .waitingForPeer
        progress = 0
        checkForVPN()

        print("PeerTransferService: Starting to advertise for region '\(region.name)'")
        advertiser = MCNearbyServiceAdvertiser(
            peer: myPeerID,
            discoveryInfo: ["region": region.name],
            serviceType: Self.serviceType
        )
        advertiser?.delegate = self
        advertiser?.startAdvertisingPeer()
    }

    /// Stops advertising and tears down the advertiser.
    func stopAdvertising() {
        advertiser?.stopAdvertisingPeer()
        advertiser = nil
    }

    // MARK: - Browser (iOS Receiver)

    /// Starts browsing for nearby macOS peers advertising region transfers.
    ///
    /// Called on iOS when the user opens the "Receive from Mac" sheet.
    func startBrowsing() {
        // Create a fresh session to avoid stale state from previous transfers
        stopBrowsing()
        createSession()

        currentRole = .receiver
        discoveredPeers = []
        receiveFailure = nil
        transferState = .waitingForPeer
        progress = 0
        isInviting = false
        checkForVPN()

        print("PeerTransferService: Starting to browse for peers")
        browser = MCNearbyServiceBrowser(
            peer: myPeerID,
            serviceType: Self.serviceType
        )
        browser?.delegate = self
        browser?.startBrowsingForPeers()
    }

    /// Stops browsing and tears down the browser.
    func stopBrowsing() {
        browser?.stopBrowsingForPeers()
        browser = nil
    }

    /// Sends an invitation to the specified peer to join the session.
    ///
    /// Called on iOS when the user taps a discovered Mac in the peer list.
    ///
    /// - Parameter peer: The ``MCPeerID`` of the Mac to connect to.
    func invitePeer(_ peer: MCPeerID) {
        guard !isInviting else {
            print("PeerTransferService: Ignoring duplicate invitation — already inviting")
            return
        }
        isInviting = true
        print("PeerTransferService: Inviting peer '\(peer.displayName)' with timeout \(Self.invitationTimeout)s")
        browser?.invitePeer(
            peer,
            to: session,
            withContext: nil,
            timeout: Self.invitationTimeout
        )
    }

    // MARK: - Send Region (macOS)

    /// Sends the queued region and all associated routes to a connected peer.
    ///
    /// Sends resources in sequence:
    /// 1. `manifest:<uuid>` — JSON-encoded ``Region`` metadata
    /// 2. `mbtiles:<uuid>` — the MBTiles tile database file
    /// 3. `routing:<uuid>` — the routing graph database (if available)
    /// 4. `savedroutes:<uuid>` — JSON array of ``SavedRoute``s associated with this region
    /// 5. `plannedroutes:<uuid>` — JSON array of ``PlannedRoute``s associated with this region
    /// 6. `waypoints:<uuid>` — JSON array of ``Waypoint``s from the transferred saved routes
    ///
    /// - Parameter peer: The connected peer to send to.
    private func sendRegion(to peer: MCPeerID) {
        guard let region = regionToSend else {
            DispatchQueue.main.async {
                self.transferState = .failed("No region selected")
            }
            return
        }

        Task { @MainActor in
            do {
                let encoder = JSONEncoder()
                encoder.dateEncodingStrategy = .iso8601
                let tmpDir = FileManager.default.temporaryDirectory
                let regionId = region.id.uuidString

                // Step 1: Send manifest
                transferState = .sendingManifest
                progress = 0
                let manifestData = try encoder.encode(region)
                let manifestURL = tmpDir.appendingPathComponent("manifest_\(regionId).json")
                try manifestData.write(to: manifestURL)

                try await sendResource(
                    at: manifestURL,
                    withName: "manifest:\(regionId)",
                    toPeer: peer
                )
                try? FileManager.default.removeItem(at: manifestURL)

                // Step 2: Send MBTiles
                transferState = .sendingMBTiles
                progress = 0
                let mbtilesURL = RegionStorage.shared.mbtilesURL(for: region)
                guard FileManager.default.fileExists(atPath: mbtilesURL.path) else {
                    transferState = .failed("MBTiles file not found")
                    return
                }

                try await sendResource(
                    at: mbtilesURL,
                    withName: "mbtiles:\(regionId)",
                    toPeer: peer
                )

                // Step 3: Send routing database (if available)
                if region.hasRoutingData {
                    transferState = .sendingRouting
                    progress = 0
                    let routingURL = RegionStorage.shared.routingDbURL(for: region)
                    if FileManager.default.fileExists(atPath: routingURL.path) {
                        try await sendResource(
                            at: routingURL,
                            withName: "routing:\(regionId)",
                            toPeer: peer
                        )
                    }
                }

                // Step 4: Send saved routes (recorded hikes) for this region
                let savedRoutes = (try? RouteStore.shared.fetchForRegion(region.id)) ?? []
                if !savedRoutes.isEmpty {
                    transferState = .sendingSavedRoutes
                    progress = 0
                    let savedRoutesData = try encoder.encode(savedRoutes)
                    let savedRoutesURL = tmpDir.appendingPathComponent("savedroutes_\(regionId).json")
                    try savedRoutesData.write(to: savedRoutesURL)

                    try await sendResource(
                        at: savedRoutesURL,
                        withName: "savedroutes:\(regionId)",
                        toPeer: peer
                    )
                    try? FileManager.default.removeItem(at: savedRoutesURL)
                    print("PeerTransferService: Sent \(savedRoutes.count) saved route(s)")

                    // Step 5: Send waypoints for the transferred saved routes
                    let waypointStore = WaypointStore.shared
                    var allWaypoints: [Waypoint] = []
                    for route in savedRoutes {
                        let routeWaypoints = (try? waypointStore.fetchForHike(route.id)) ?? []
                        allWaypoints.append(contentsOf: routeWaypoints)
                    }
                    if !allWaypoints.isEmpty {
                        transferState = .sendingWaypoints
                        progress = 0
                        let waypointsData = try encoder.encode(allWaypoints)
                        let waypointsURL = tmpDir.appendingPathComponent("waypoints_\(regionId).json")
                        try waypointsData.write(to: waypointsURL)

                        try await sendResource(
                            at: waypointsURL,
                            withName: "waypoints:\(regionId)",
                            toPeer: peer
                        )
                        try? FileManager.default.removeItem(at: waypointsURL)
                        print("PeerTransferService: Sent \(allWaypoints.count) waypoint(s)")
                    }
                }

                // Step 6: Send planned routes for this region
                let plannedRoutes = try PlannedRouteStore.shared.fetchForRegion(region.id)
                if !plannedRoutes.isEmpty {
                    transferState = .sendingPlannedRoutes
                    progress = 0
                    let plannedRoutesData = try encoder.encode(plannedRoutes)
                    let plannedRoutesURL = tmpDir.appendingPathComponent("plannedroutes_\(regionId).json")
                    try plannedRoutesData.write(to: plannedRoutesURL)

                    try await sendResource(
                        at: plannedRoutesURL,
                        withName: "plannedroutes:\(regionId)",
                        toPeer: peer
                    )
                    try? FileManager.default.removeItem(at: plannedRoutesURL)
                    print("PeerTransferService: Sent \(plannedRoutes.count) planned route(s)")
                }

                // Send completion sentinel so receiver knows all resources are done
                let doneData = Data("done".utf8)
                let doneURL = tmpDir.appendingPathComponent("done_\(regionId).txt")
                try doneData.write(to: doneURL)
                try await sendResource(
                    at: doneURL,
                    withName: "done:\(regionId)",
                    toPeer: peer
                )
                try? FileManager.default.removeItem(at: doneURL)

                transferState = .completed
                progress = 1.0
            } catch {
                transferState = .failed(error.localizedDescription)
            }
        }
    }

    /// Sends a single resource file to a peer and awaits completion.
    ///
    /// Wraps `MCSession.sendResource(at:withName:toPeer:withCompletionHandler:)` in
    /// an async/await interface and observes the returned `Progress` to update
    /// the published ``progress`` property.
    ///
    /// - Parameters:
    ///   - url: The local file URL to send.
    ///   - name: The resource name (includes type prefix and UUID).
    ///   - peer: The target peer.
    /// - Throws: If the send operation fails.
    private func sendResource(at url: URL, withName name: String, toPeer peer: MCPeerID) async throws {
        try await withCheckedThrowingContinuation { (continuation: CheckedContinuation<Void, Error>) in
            let sendProgress = session.sendResource(
                at: url,
                withName: name,
                toPeer: peer
            ) { error in
                if let error = error {
                    continuation.resume(throwing: error)
                } else {
                    continuation.resume()
                }
            }

            if let sendProgress = sendProgress {
                self.progressObservation = sendProgress.observe(\.fractionCompleted) { [weak self] prog, _ in
                    DispatchQueue.main.async {
                        self?.progress = prog.fractionCompleted
                    }
                }
            }
        }
    }

    // MARK: - Disconnect

    /// Disconnects from all peers and resets state.
    func disconnect() {
        session.disconnect()
        stopAdvertising()
        stopBrowsing()
        progressObservation = nil
        regionToSend = nil
        receivedManifest = nil
        isInviting = false
        currentRole = nil

        DispatchQueue.main.async {
            self.transferState = .idle
            self.discoveredPeers = []
            self.connectedPeers = []
            self.progress = 0
            self.vpnWarning = nil
        }
    }
}

// MARK: - MCSessionDelegate

extension PeerTransferService: MCSessionDelegate {

    /// Called when a peer's connection state changes.
    func session(_ session: MCSession, peer peerID: MCPeerID, didChange state: MCSessionState) {
        let stateDesc: String
        switch state {
        case .connected: stateDesc = "connected"
        case .connecting: stateDesc = "connecting"
        case .notConnected: stateDesc = "notConnected"
        @unknown default: stateDesc = "unknown"
        }
        print("PeerTransferService: Peer '\(peerID.displayName)' state changed to \(stateDesc)")

        DispatchQueue.main.async {
            switch state {
            case .connected:
                if !self.connectedPeers.contains(peerID) {
                    self.connectedPeers.append(peerID)
                }
                self.transferState = .connected
                // Auto-start sending if this device is the sender
                if self.currentRole == .sender {
                    self.sendRegion(to: peerID)
                }

            case .notConnected:
                self.connectedPeers.removeAll { $0 == peerID }
                self.isInviting = false
                if self.connectedPeers.isEmpty {
                    // Only mark failed if we were mid-transfer
                    switch self.transferState {
                    case .sendingManifest, .sendingMBTiles, .sendingRouting,
                         .sendingSavedRoutes, .sendingPlannedRoutes, .sendingWaypoints:
                        self.transferState = .failed("Peer disconnected")
                    default:
                        break
                    }
                }

            case .connecting:
                break

            @unknown default:
                break
            }
        }
    }

    /// Called when data is received (not used — we use resource transfer instead).
    func session(_ session: MCSession, didReceive data: Data, fromPeer peerID: MCPeerID) {
        // Not used for region transfer
    }

    /// Called when a stream is received (not used).
    func session(_ session: MCSession, didReceive stream: InputStream, withName streamName: String, fromPeer peerID: MCPeerID) {
        // Not used for region transfer
    }

    /// Called when a resource transfer begins on the receiver side.
    ///
    /// Observes the `Progress` object to update the UI with transfer progress.
    func session(
        _ session: MCSession,
        didStartReceivingResourceWithName resourceName: String,
        fromPeer peerID: MCPeerID,
        with transferProgress: Progress
    ) {
        DispatchQueue.main.async {
            // The transfer has failed: keep showing why, not the sender's progress
            guard self.receiveFailure == nil || resourceName.hasPrefix("manifest:") else { return }
            if resourceName.hasPrefix("manifest:") {
                self.transferState = .sendingManifest
            } else if resourceName.hasPrefix("mbtiles:") {
                self.transferState = .sendingMBTiles
            } else if resourceName.hasPrefix("routing:") {
                self.transferState = .sendingRouting
            } else if resourceName.hasPrefix("savedroutes:") {
                self.transferState = .sendingSavedRoutes
            } else if resourceName.hasPrefix("plannedroutes:") {
                self.transferState = .sendingPlannedRoutes
            } else if resourceName.hasPrefix("waypoints:") {
                self.transferState = .sendingWaypoints
            }
            self.progress = 0
        }

        progressObservation = transferProgress.observe(\.fractionCompleted) { [weak self] prog, _ in
            DispatchQueue.main.async {
                self?.progress = prog.fractionCompleted
            }
        }
    }

    /// Called when a resource transfer completes on the receiver side.
    ///
    /// Parses the resource name prefix to determine the file type, then copies it
    /// to the appropriate location in ``RegionStorage``.
    func session(
        _ session: MCSession,
        didFinishReceivingResourceWithName resourceName: String,
        fromPeer peerID: MCPeerID,
        at localURL: URL?,
        withError error: Error?
    ) {
        DispatchQueue.main.async {
            if let error = error {
                self.failReceive(error.localizedDescription)
                return
            }

            guard let localURL = localURL else {
                self.failReceive("No file received")
                return
            }

            self.handleReceivedResource(name: resourceName, at: localURL)
        }
    }

    /// Marks the transfer being received as failed, for the rest of that transfer.
    ///
    /// - Parameter message: Why it failed, shown to the user.
    private func failReceive(_ message: String) {
        receiveFailure = message
        transferState = .failed(message)
    }

    /// Processes a received resource file based on its name prefix.
    ///
    /// Once a resource has failed, the rest of the transfer is dropped and `done:` leaves
    /// the state at failed: the region is not listed, so "completed" would be false.
    /// Internal, not private, so the tests can call it.
    ///
    /// - Parameters:
    ///   - name: The resource name (e.g., `"manifest:<uuid>"`, `"mbtiles:<uuid>"`).
    ///   - localURL: The temporary file URL where the resource was saved.
    func handleReceivedResource(name: String, at localURL: URL) {
        // Guarantee the received temp file is removed on every exit path. For the
        // mbtiles/routing cases this is a no-op on success (moveItem already
        // consumed it) but reclaims the file on the early-return guard failures and
        // save errors that previously leaked it.
        defer { try? FileManager.default.removeItem(at: localURL) }

        let components = name.split(separator: ":", maxSplits: 1)
        guard components.count == 2 else {
            failReceive("Invalid resource name: \(name)")
            return
        }

        let prefix = String(components[0])
        let uuidString = String(components[1])

        if prefix == "manifest" {
            // A manifest starts a new transfer
            receiveFailure = nil
        } else if let receiveFailure {
            print("PeerTransferService: Dropped '\(prefix)' after a failed transfer: \(receiveFailure)")
            transferState = .failed(receiveFailure)
            if prefix == "done" {
                receivedManifest = nil
            }
            return
        }

        switch prefix {
        case "manifest":
            do {
                let data = try Data(contentsOf: localURL)
                let region = try JSONDecoder().decode(Region.self, from: data)
                receivedManifest = region
                print("PeerTransferService: Received manifest for '\(region.name)'")
            } catch {
                failReceive("Failed to decode manifest: \(error.localizedDescription)")
                return
            }
            do {
                // Fail before the map file arrives: a region cannot be added to a list
                // that cannot be read (#125)
                try RegionStorage.shared.loadRegionsOrThrow()
            } catch {
                failReceive(error.localizedDescription)
            }

        case "mbtiles":
            guard let region = receivedManifest, region.id.uuidString == uuidString else {
                failReceive("Received MBTiles without matching manifest")
                return
            }
            let destURL = RegionStorage.shared.mbtilesURL(for: region)
            do {
                if FileManager.default.fileExists(atPath: destURL.path) {
                    try FileManager.default.removeItem(at: destURL)
                }
                try FileManager.default.moveItem(at: localURL, to: destURL)
                print("PeerTransferService: Saved MBTiles to \(destURL.lastPathComponent)")

                // Save region metadata now so the region is available even if routes follow
                try RegionStorage.shared.saveRegion(region)
            } catch {
                failReceive("Failed to save MBTiles: \(error.localizedDescription)")
            }

        case "routing":
            guard let region = receivedManifest, region.id.uuidString == uuidString else {
                failReceive("Received routing DB without matching manifest")
                return
            }
            let destURL = RegionStorage.shared.routingDbURL(for: region)
            do {
                if FileManager.default.fileExists(atPath: destURL.path) {
                    try FileManager.default.removeItem(at: destURL)
                }
                try FileManager.default.moveItem(at: localURL, to: destURL)
                // Re-save region metadata to reflect routing data availability
                try RegionStorage.shared.saveRegion(region)
                print("PeerTransferService: Saved routing DB for '\(region.name)'")
            } catch {
                failReceive("Failed to save routing DB: \(error.localizedDescription)")
            }

        case "savedroutes":
            do {
                let decoder = JSONDecoder()
                decoder.dateDecodingStrategy = .iso8601
                let data = try Data(contentsOf: localURL)
                let routes = try decoder.decode([SavedRoute].self, from: data)
                for var route in routes {
                    route.cloudKitRecordID = nil // the sender's iCloud, not ours (#91)
                    try RouteStore.shared.insert(route)
                }
                print("PeerTransferService: Imported \(routes.count) saved route(s)")
            } catch {
                print("PeerTransferService: Failed to import saved routes: \(error.localizedDescription)")
            }

        case "plannedroutes":
            do {
                let decoder = JSONDecoder()
                decoder.dateDecodingStrategy = .iso8601
                let data = try Data(contentsOf: localURL)
                let routes = try decoder.decode([PlannedRoute].self, from: data)
                for var route in routes {
                    route.cloudKitRecordID = nil // the sender's iCloud, not ours (#91)
                    try PlannedRouteStore.shared.save(route)
                }
                print("PeerTransferService: Imported \(routes.count) planned route(s)")
            } catch {
                print("PeerTransferService: Failed to import planned routes: \(error.localizedDescription)")
            }

        case "waypoints":
            do {
                let decoder = JSONDecoder()
                decoder.dateDecodingStrategy = .iso8601
                let data = try Data(contentsOf: localURL)
                let waypoints = try decoder.decode([Waypoint].self, from: data)
                for var waypoint in waypoints {
                    waypoint.cloudKitRecordID = nil // the sender's iCloud, not ours (#91)
                    try WaypointStore.shared.insert(waypoint)
                }
                print("PeerTransferService: Imported \(waypoints.count) waypoint(s)")
            } catch {
                print("PeerTransferService: Failed to import waypoints: \(error.localizedDescription)")
            }

        case "done":
            let regionName = receivedManifest?.name ?? "unknown"
            transferState = .completed
            progress = 1.0
            receivedManifest = nil
            print("PeerTransferService: Transfer complete for '\(regionName)'")

        default:
            print("PeerTransferService: Unknown resource type '\(prefix)', ignoring")
        }
    }
}

// MARK: - MCNearbyServiceAdvertiserDelegate (macOS sender)

extension PeerTransferService: MCNearbyServiceAdvertiserDelegate {

    /// Auto-accepts incoming invitations from iOS devices.
    func advertiser(
        _ advertiser: MCNearbyServiceAdvertiser,
        didReceiveInvitationFromPeer peerID: MCPeerID,
        withContext context: Data?,
        invitationHandler: @escaping (Bool, MCSession?) -> Void
    ) {
        print("PeerTransferService: Received invitation from \(peerID.displayName)")
        invitationHandler(true, session)
    }

    /// Logs advertiser errors.
    func advertiser(_ advertiser: MCNearbyServiceAdvertiser, didNotStartAdvertisingPeer error: Error) {
        print("PeerTransferService: Failed to advertise: \(error.localizedDescription)")
        DispatchQueue.main.async {
            self.transferState = .failed("Failed to advertise: \(error.localizedDescription)")
        }
    }
}

// MARK: - MCNearbyServiceBrowserDelegate (iOS receiver)

extension PeerTransferService: MCNearbyServiceBrowserDelegate {

    /// Called when a nearby Mac is discovered.
    func browser(_ browser: MCNearbyServiceBrowser, foundPeer peerID: MCPeerID, withDiscoveryInfo info: [String: String]?) {
        print("PeerTransferService: Discovered peer '\(peerID.displayName)'")
        DispatchQueue.main.async {
            // Filter by displayName since MCPeerID equality is object-identity based
            if !self.discoveredPeers.contains(where: { $0.displayName == peerID.displayName }) {
                self.discoveredPeers.append(peerID)
            }
        }
    }

    /// Called when a previously discovered Mac is no longer available.
    func browser(_ browser: MCNearbyServiceBrowser, lostPeer peerID: MCPeerID) {
        DispatchQueue.main.async {
            self.discoveredPeers.removeAll { $0 == peerID }
        }
    }

    /// Logs browser errors.
    func browser(_ browser: MCNearbyServiceBrowser, didNotStartBrowsingForPeers error: Error) {
        print("PeerTransferService: Failed to browse: \(error.localizedDescription)")
        DispatchQueue.main.async {
            self.transferState = .failed("Failed to browse: \(error.localizedDescription)")
        }
    }
}
