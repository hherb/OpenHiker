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

/// The root content view of the iOS companion app.
///
/// Presents an adaptive interface that switches layout based on horizontal size class:
/// - **iPhone** (compact width): ``TabView`` with six tabs (unchanged behaviour)
/// - **iPad** (regular width): ``NavigationSplitView`` with a persistent sidebar
///   and a detail column, following Apple's iPad navigation guidelines
///
/// Both layouts expose the same feature set:
/// - **Regions**: Select and download new map regions from OpenTopoMap
/// - **Downloaded**: View, manage, and transfer previously downloaded regions
/// - **Hikes**: Review saved hikes with track overlay, elevation profile, and stats
/// - **Routes**: Plan routes and manage planned routes for watch navigation
/// - **Waypoints**: Browse all waypoints across hikes (iPad sidebar only, embedded in Hikes on iPhone)
/// - **Community**: Browse and download shared routes from the OpenHikerRoutes repository
/// - **Watch**: Monitor Apple Watch connectivity and manage file transfers
struct ContentView: View {
    @EnvironmentObject var watchConnectivity: WatchConnectivityManager
    @EnvironmentObject var directionsHandler: DirectionsRequestHandler

    /// The horizontal size class used to switch between iPhone (compact) and iPad (regular) layouts.
    @Environment(\.horizontalSizeClass) private var horizontalSizeClass

    /// The currently selected tab index (0 = Navigate, 1 = Regions, 2 = Downloaded, 3 = Hikes, 4 = Routes, 5 = Community, 6 = Watch).
    @State private var selectedTab = 0

    /// The currently selected sidebar section on iPad.
    @State private var sidebarSelection: SidebarSection? = .navigate

    /// Result of the last iCloud sync; failures show in a banner above every tab (#78).
    @ObservedObject private var syncStatus = CloudSyncStatus.shared

    var body: some View {
        Group {
            if horizontalSizeClass == .regular {
                iPadLayout
            } else {
                iPhoneLayout
            }
        }
        .safeAreaInset(edge: .top, spacing: 0) {
            VStack(spacing: 0) {
                CloudSyncErrorBanner(errors: syncStatus.errors, isSyncing: syncStatus.isSyncing)
                CloudAccountNoticeBanner(notice: syncStatus.accountNotice)
            }
        }
        .onReceive(NotificationCenter.default.publisher(
            for: DirectionsRequestHandler.routeComputedNotification
        )) { _ in
            navigateToRoutesTab()
        }
    }

    /// Switches the UI to the Routes tab/section so the user sees the newly
    /// computed route from an Apple Maps directions request.
    private func navigateToRoutesTab() {
        if horizontalSizeClass == .regular {
            sidebarSelection = .routes
        } else {
            selectedTab = 4
        }
    }

    // MARK: - iPhone Layout (TabView)

    /// The standard iPhone tab-based layout (unchanged from before iPad support was added).
    private var iPhoneLayout: some View {
        TabView(selection: $selectedTab) {
            iOSNavigationView()
                .tabItem {
                    Label("Navigate", systemImage: "location.north.fill")
                }
                .tag(0)

            RegionSelectorView()
                .tabItem {
                    Label("Regions", systemImage: "map")
                }
                .tag(1)

            RegionsListView()
                .tabItem {
                    Label("Downloaded", systemImage: "arrow.down.circle")
                }
                .tag(2)

            HikesListView()
                .tabItem {
                    Label("Hikes", systemImage: "figure.hiking")
                }
                .tag(3)

            PlannedRoutesListView(onNavigateToRegions: { selectedTab = 1 })
                .tabItem {
                    Label("Routes", systemImage: "arrow.triangle.turn.up.right.diamond")
                }
                .tag(4)

            CommunityBrowseView()
                .tabItem {
                    Label("Community", systemImage: "globe")
                }
                .tag(5)

            WatchSyncView()
                .tabItem {
                    Label("Watch", systemImage: "applewatch")
                }
                .tag(6)
        }
    }

    // MARK: - iPad Layout (NavigationSplitView)

    /// The iPad sidebar + detail layout using ``NavigationSplitView``.
    ///
    /// The sidebar lists all sections via ``SidebarView``. The detail column
    /// renders the appropriate view for the selected section, each wrapped in
    /// its own ``NavigationStack`` for independent navigation.
    private var iPadLayout: some View {
        NavigationSplitView {
            SidebarView(selection: $sidebarSelection)
        } detail: {
            switch sidebarSelection {
            case .navigate:
                NavigationStack {
                    iOSNavigationView()
                }
            case .regions:
                NavigationStack {
                    RegionSelectorView()
                }
            case .downloaded:
                NavigationStack {
                    RegionsListView()
                }
            case .hikes:
                NavigationStack {
                    HikesListView()
                }
            case .routes:
                NavigationStack {
                    PlannedRoutesListView(onNavigateToRegions: { sidebarSelection = .regions })
                }
            case .waypoints:
                NavigationStack {
                    WaypointsListView()
                }
            case .community:
                NavigationStack {
                    CommunityBrowseView()
                }
            case .watch:
                NavigationStack {
                    WatchSyncView()
                }
            case nil:
                ContentUnavailableView(
                    "Select a Section",
                    systemImage: "sidebar.left",
                    description: Text("Choose a section from the sidebar.")
                )
            }
        }
    }
}

// MARK: - iCloud Sync Error Banner

/// Red banner listing the parts of the last iCloud sync that failed (#78).
///
/// Shows nothing when `errors` is empty. "Retry" starts a new sync and turns into a
/// spinner while it runs (#84); the close button hides the banner until a later sync
/// fails again.
struct CloudSyncErrorBanner: View {
    /// Entries from ``CloudSyncStatus/errors``.
    let errors: [String]

    /// ``CloudSyncStatus/isSyncing``: shows a spinner instead of "Retry".
    let isSyncing: Bool

    var body: some View {
        if !errors.isEmpty {
            HStack(alignment: .top) {
                Label(
                    "iCloud sync failed:\n" + errors.joined(separator: "\n"),
                    systemImage: "exclamationmark.icloud.fill"
                )
                .font(.footnote)
                .frame(maxWidth: .infinity, alignment: .leading)

                if isSyncing {
                    ProgressView()
                        .accessibilityLabel("Syncing")
                } else {
                    Button("Retry") {
                        Task { await CloudSyncManager.shared.performSync() }
                    }
                    .font(.footnote)
                }

                Button {
                    CloudSyncStatus.shared.dismissErrors()
                } label: {
                    Image(systemName: "xmark")
                }
                .accessibilityLabel("Dismiss")
            }
            .padding()
            .background(.red.opacity(0.15))
        }
    }
}

/// Grey notice that iCloud sync is off because no account is signed in (#84).
///
/// Not an error: the user may not use iCloud. Shows nothing when `notice` is `nil`; the
/// close button hides it until a sync finds the account status changed.
struct CloudAccountNoticeBanner: View {
    /// ``CloudSyncStatus/accountNotice``.
    let notice: String?

    var body: some View {
        if let notice {
            HStack(alignment: .top) {
                Label(notice, systemImage: "icloud.slash")
                    .font(.footnote)
                    .foregroundStyle(.secondary)
                    .frame(maxWidth: .infinity, alignment: .leading)

                Button {
                    CloudSyncStatus.shared.dismissAccountNotice()
                } label: {
                    Image(systemName: "xmark")
                }
                .accessibilityLabel("Dismiss")
            }
            .padding()
            .background(.gray.opacity(0.15))
        }
    }
}

// MARK: - Planned Routes List View

/// Orange banner listing planned-route files that could not be read (#75).
///
/// Shows ``PlannedRouteStore/loadErrors``, and nothing when there are none. Used above the
/// iOS route lists so a read failure is never mistaken for "no routes". "Delete Unreadable
/// Files" deletes them after a confirmation, then syncs to bring back iCloud copies (#80).
struct PlannedRouteLoadErrorsBanner: View {
    @ObservedObject private var routeStore = PlannedRouteStore.shared

    /// Whether the delete confirmation is showing.
    @State private var confirmingDelete = false

    /// Why the last delete failed, shown in an alert; `nil` when none failed.
    @State private var deleteError: String?

    /// The unreadable files the open confirmation names, taken when it opened, so a file
    /// that becomes unreadable meanwhile is never deleted unconfirmed (#104).
    @State private var filesToDelete: [URL] = []

    var body: some View {
        if !routeStore.loadErrors.isEmpty {
            VStack(alignment: .leading, spacing: 8) {
                Label(
                    "Some planned routes could not be read:\n" + routeStore.loadErrors.joined(separator: "\n"),
                    systemImage: "exclamationmark.triangle.fill"
                )
                if !routeStore.unreadableFiles.isEmpty {
                    Button("Delete Unreadable Files", role: .destructive) {
                        filesToDelete = routeStore.unreadableFiles
                        confirmingDelete = true
                    }
                }
            }
            .font(.footnote)
            .frame(maxWidth: .infinity, alignment: .leading)
            .padding()
            .background(.orange.opacity(0.15))
            .confirmationDialog(
                "Delete \(filesToDelete.count) unreadable route files?",
                isPresented: $confirmingDelete,
                titleVisibility: .visible
            ) {
                Button("Delete", role: .destructive) {
                    do {
                        try routeStore.deleteUnreadableFiles(filesToDelete)
                    } catch {
                        deleteError = error.localizedDescription
                    }
                    // Also after a partial failure: brings back the iCloud copies of the deleted
                    // routes, if any, and replaces the sync messages that name them.
                    Task { await CloudSyncManager.shared.performSync() }
                }
            } message: {
                Text("This cannot be undone. If iCloud holds a copy of a route, the next sync brings it back.")
            }
            .alert(
                "Could Not Delete Files",
                isPresented: Binding(get: { deleteError != nil }, set: { if !$0 { deleteError = nil } })
            ) {
                Button("OK", role: .cancel) {}
            } message: {
                Text(deleteError ?? "")
            }
        }
    }
}

/// Displays a list of all planned routes with options to plan new routes.
///
/// Each route shows its name, distance, estimated time, and creation date.
/// Tapping a route opens ``RouteDetailView`` for full details and watch transfer.
/// The "+" button opens a region picker so the user can choose a downloaded region
/// (with routing data) before entering ``RoutePlanningView``.
struct PlannedRoutesListView: View {
    @ObservedObject private var routeStore = PlannedRouteStore.shared
    @ObservedObject private var regionStorage = RegionStorage.shared
    @EnvironmentObject var watchConnectivity: WatchConnectivityManager
    @EnvironmentObject var directionsHandler: DirectionsRequestHandler

    /// Closure to navigate the user to the Regions tab for downloading a new region.
    var onNavigateToRegions: () -> Void = {}

    /// The selected region for route planning (needs routing data).
    /// Setting this non-nil triggers the route planning sheet via `.sheet(item:)`.
    @State private var selectedRegion: Region?

    /// Whether the region picker is displayed.
    @State private var showingRegionPicker = false

    /// Route currently being renamed (triggers the rename alert).
    @State private var routeToRename: PlannedRoute?

    /// Text field binding for the rename alert.
    @State private var routeRenameText = ""

    /// Whether the rename alert is displayed.
    @State private var showRouteRenameAlert = false

    /// Navigation path for programmatic navigation to route detail.
    @State private var navigationPath = NavigationPath()

    /// Regions that have routing data available.
    private var routableRegions: [Region] {
        regionStorage.regions.filter { $0.hasRoutingData }
    }

    /// Regions that have been downloaded but lack routing data.
    private var nonRoutableRegions: [Region] {
        regionStorage.regions.filter { !$0.hasRoutingData }
    }

    var body: some View {
        NavigationStack(path: $navigationPath) {
            ZStack {
                Group {
                    if routeStore.routes.isEmpty && routeStore.loadErrors.isEmpty
                        && !directionsHandler.isProcessing {
                        ContentUnavailableView(
                            "No Planned Routes",
                            systemImage: "arrow.triangle.turn.up.right.diamond",
                            description: Text("Plan a route to get turn-by-turn navigation on your Apple Watch.")
                        )
                    } else {
                        routesList
                    }
                }

                // Processing overlay shown while an Apple Maps directions request is being computed.
                if directionsHandler.isProcessing {
                    directionsProcessingOverlay
                }
            }
            // Route files that could not be read (#75); shown even when the list is empty.
            .safeAreaInset(edge: .top) {
                PlannedRouteLoadErrorsBanner()
            }
            .navigationTitle("Planned Routes")
            .navigationDestination(for: PlannedRoute.ID.self) { routeId in
                if let route = routeStore.routes.first(where: { $0.id == routeId }) {
                    RouteDetailView(route: route, onUpdate: {
                        routeStore.loadAll()
                    })
                }
            }
            .toolbar {
                ToolbarItem(placement: .primaryAction) {
                    Button {
                        showingRegionPicker = true
                    } label: {
                        Image(systemName: "plus")
                    }
                }
            }
            .onAppear {
                routeStore.loadAll()
            }
            .onReceive(NotificationCenter.default.publisher(
                for: DirectionsRequestHandler.routeComputedNotification
            )) { notification in
                // Auto-navigate to the newly computed route from Apple Maps.
                if let route = notification.object as? PlannedRoute {
                    // Small delay to ensure the route store has updated.
                    DispatchQueue.main.asyncAfter(deadline: .now() + 0.3) {
                        navigationPath.append(route.id)
                    }
                }
            }
            .fullScreenCover(item: $selectedRegion) { region in
                RoutePlanningView(region: region)
            }
            .sheet(isPresented: $showingRegionPicker) {
                regionPickerSheet
            }
            .alert("Rename Route", isPresented: $showRouteRenameAlert) {
                TextField("Route name", text: $routeRenameText)
                Button("Cancel", role: .cancel) {
                    routeToRename = nil
                }
                Button("Rename") {
                    if var route = routeToRename,
                       !routeRenameText.trimmingCharacters(in: .whitespaces).isEmpty {
                        route.name = routeRenameText.trimmingCharacters(in: .whitespaces)
                        route.modifiedAt = Date()
                        try? PlannedRouteStore.shared.save(route)
                        routeStore.loadAll()
                        Task { await CloudSyncManager.shared.performSync() }
                    }
                    routeToRename = nil
                }
            } message: {
                Text("Enter a new name for this route.")
            }
        }
    }

    /// An overlay shown while an Apple Maps directions request is being processed.
    ///
    /// Displays a spinner and message so the user knows the app is computing a route.
    private var directionsProcessingOverlay: some View {
        VStack(spacing: 16) {
            ProgressView()
                .scaleEffect(1.5)
            Text("Computing route from Apple Maps…")
                .font(.headline)
            Text("Finding the best hiking trail between your start and destination.")
                .font(.subheadline)
                .foregroundStyle(.secondary)
                .multilineTextAlignment(.center)
        }
        .padding(32)
        .background(.ultraThinMaterial, in: RoundedRectangle(cornerRadius: 16))
        .padding()
    }

    /// The list of saved planned routes.
    private var routesList: some View {
        List {
            ForEach(routeStore.routes) { route in
                NavigationLink(value: route.id) {
                    plannedRouteRow(route)
                }
                .contextMenu {
                    Button {
                        routeToRename = route
                        routeRenameText = route.name
                        showRouteRenameAlert = true
                    } label: {
                        Label("Rename", systemImage: "pencil")
                    }
                }
            }
            .onDelete(perform: deleteRoutes)
        }
    }

    /// A single row in the planned routes list.
    ///
    /// - Parameter route: The planned route to display.
    /// - Returns: A view for the list row.
    private func plannedRouteRow(_ route: PlannedRoute) -> some View {
        VStack(alignment: .leading, spacing: 4) {
            HStack {
                Text(route.name)
                    .font(.headline)
                Spacer()
                Image(systemName: route.mode == .hiking ? "figure.hiking" : "bicycle")
                    .foregroundStyle(.secondary)
            }

            HStack {
                Label(
                    HikeStatsFormatter.formatDistance(route.totalDistance, useMetric: true),
                    systemImage: "ruler"
                )
                Spacer()
                Label(route.formattedDuration, systemImage: "clock")
                Spacer()
                Label(
                    "+\(HikeStatsFormatter.formatElevation(route.elevationGain, useMetric: true))",
                    systemImage: "arrow.up.right"
                )
            }
            .font(.caption)
            .foregroundStyle(.secondary)

            Text(route.formattedDate)
                .font(.caption2)
                .foregroundStyle(.tertiary)
        }
        .padding(.vertical, 4)
    }

    /// A sheet for picking which downloaded region to plan a route in.
    ///
    /// Handles three cases:
    /// - **No regions at all**: guides the user to download a region first, or says why
    ///   the region list cannot be read.
    /// - **Regions without routing data**: shows them as disabled with an explanation.
    /// - **Routable regions**: lists them for selection, opening ``RoutePlanningView``.
    private var regionPickerSheet: some View {
        NavigationStack {
            Group {
                if regionStorage.regions.isEmpty {
                    ContentUnavailableView {
                        Label(
                            regionStorage.loadError == nil ? "No Regions Downloaded" : "Cannot Read Regions",
                            systemImage: "map"
                        )
                    } description: {
                        Text(
                            regionStorage.loadError
                                ?? "Download a map region with routing data enabled before planning a route."
                        )
                    } actions: {
                        Button {
                            showingRegionPicker = false
                            onNavigateToRegions()
                        } label: {
                            Label("Go to Regions", systemImage: "map.fill")
                        }
                        .buttonStyle(.borderedProminent)
                    }
                } else {
                    List {
                        if !routableRegions.isEmpty {
                            Section {
                                ForEach(routableRegions) { region in
                                    Button {
                                        let picked = region
                                        showingRegionPicker = false
                                        // Delay presenting the route planning sheet until the
                                        // region picker sheet has finished dismissing.
                                        // Setting selectedRegion triggers .sheet(item:).
                                        DispatchQueue.main.asyncAfter(deadline: .now() + 0.5) {
                                            selectedRegion = picked
                                        }
                                    } label: {
                                        regionRow(region, enabled: true)
                                    }
                                }
                            } header: {
                                Text("Ready for Route Planning")
                            }
                        }

                        if !nonRoutableRegions.isEmpty {
                            Section {
                                ForEach(nonRoutableRegions) { region in
                                    regionRow(region, enabled: false)
                                }
                            } header: {
                                Text("No Routing Data")
                            } footer: {
                                Text("Re-download these regions with routing enabled to plan routes on them.")
                            }
                        }

                        Section {
                            Button {
                                showingRegionPicker = false
                                onNavigateToRegions()
                            } label: {
                                Label("Download New Region", systemImage: "square.and.arrow.down")
                            }
                        }
                    }
                }
            }
            .navigationTitle("Select Region")
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button("Cancel") { showingRegionPicker = false }
                }
            }
        }
    }

    /// A row displaying region info in the picker sheet.
    ///
    /// - Parameters:
    ///   - region: The region to display.
    ///   - enabled: Whether the region is selectable (has routing data).
    /// - Returns: A styled row view.
    private func regionRow(_ region: Region, enabled: Bool) -> some View {
        VStack(alignment: .leading, spacing: 4) {
            HStack {
                Text(region.name)
                    .font(.headline)
                Spacer()
                if enabled {
                    Image(systemName: "arrow.triangle.turn.up.right.diamond.fill")
                        .foregroundStyle(.green)
                        .font(.caption)
                }
            }

            HStack {
                Label("\(region.tileCount) tiles", systemImage: "square.grid.3x3")
                Spacer()
                Label(
                    String(format: "%.1f km²", region.areaCoveredKm2),
                    systemImage: "map"
                )
            }
            .font(.caption)
            .foregroundStyle(.secondary)

            Text("Zoom \(region.zoomLevels.lowerBound)-\(region.zoomLevels.upperBound)")
                .font(.caption2)
                .foregroundStyle(.tertiary)
        }
        .padding(.vertical, 2)
        .opacity(enabled ? 1.0 : 0.5)
    }

    /// Deletes planned routes at the given index offsets.
    ///
    /// Logs and surfaces errors to the user if deletion fails.
    ///
    /// - Parameter offsets: The index positions of the routes to delete.
    private func deleteRoutes(at offsets: IndexSet) {
        for index in offsets {
            let route = routeStore.routes[index]
            do {
                try PlannedRouteStore.shared.delete(id: route.id)
            } catch {
                print("Failed to delete planned route \(route.id): \(error.localizedDescription)")
            }
        }
    }
}

// MARK: - Downloaded Regions List

/// Displays a list of all downloaded offline map regions.
///
/// Each region row shows the region name, file size, tile count, zoom levels,
/// and area covered. Users can delete regions via swipe or edit mode, and
/// transfer individual regions to the Apple Watch.
struct RegionsListView: View {
    @ObservedObject private var storage = RegionStorage.shared
    @EnvironmentObject var watchConnectivity: WatchConnectivityManager

    /// Whether the peer receive sheet is showing.
    @State private var showingPeerReceive = false

    /// Region to send via peer-to-peer transfer (triggers the send sheet).
    @State private var regionToSend: Region?

    /// Region selected for route planning (triggers full-screen cover).
    @State private var regionForPlanning: Region?

    /// Whether the "no routing data" alert is shown.
    @State private var showNoRoutingAlert = false

    /// Region currently being renamed (triggers the rename alert).
    @State private var regionToRename: Region?

    /// Text field binding for the rename alert.
    @State private var renameText = ""

    /// Whether the rename alert is displayed.
    @State private var showRenameAlert = false

    /// Why the last rename or delete failed, shown in an alert; `nil` when no alert is due.
    @State private var regionError: String?

    var body: some View {
        NavigationStack {
            Group {
                if storage.regions.isEmpty && storage.loadError == nil {
                    ContentUnavailableView(
                        "No Regions Downloaded",
                        systemImage: "map",
                        description: Text("Select an area on the map to download offline tiles for your Apple Watch.")
                    )
                } else {
                    List {
                        ForEach(storage.regions) { region in
                            Button {
                                if region.hasRoutingData {
                                    regionForPlanning = region
                                } else {
                                    showNoRoutingAlert = true
                                }
                            } label: {
                                RegionRowView(
                                    region: region,
                                    completionProblem: storage.completionProblems[region.id],
                                    onTransfer: { transferToWatch(region) }
                                )
                            }
                            .buttonStyle(.plain)
                            .contextMenu {
                                Button {
                                    regionToRename = region
                                    renameText = region.name
                                    showRenameAlert = true
                                } label: {
                                    Label("Rename", systemImage: "pencil")
                                }
                                if region.hasRoutingData {
                                    Button {
                                        regionForPlanning = region
                                    } label: {
                                        Label("Plan Route", systemImage: "arrow.triangle.turn.up.right.diamond")
                                    }
                                }
                                Button {
                                    regionToSend = region
                                } label: {
                                    Label("Share with nearby device", systemImage: "square.and.arrow.up")
                                }
                            }
                        }
                        .onDelete(perform: deleteRegions)
                    }
                }
            }
            // The region list could not be read (#125); shown even when the list is empty.
            .safeAreaInset(edge: .top) {
                if let loadError = storage.loadError {
                    Label(
                        loadError + "\n" + RegionListError.unreadableAdvice,
                        systemImage: "exclamationmark.triangle.fill"
                    )
                        .font(.footnote)
                        .frame(maxWidth: .infinity, alignment: .leading)
                        .padding()
                        .background(.orange.opacity(0.15))
                }
            }
            .navigationTitle("Downloaded Regions")
            .toolbar {
                ToolbarItem(placement: .navigationBarLeading) {
                    Button {
                        showingPeerReceive = true
                    } label: {
                        Image(systemName: "square.and.arrow.down")
                    }
                    .help("Receive from nearby device")
                }
                ToolbarItem(placement: .navigationBarTrailing) {
                    EditButton()
                }
            }
            .alert("No Routing Data", isPresented: $showNoRoutingAlert) {
                Button("OK", role: .cancel) {}
            } message: {
                Text("Re-download this region with routing enabled to plan routes on it.")
            }
        }
        .onAppear {
            storage.loadRegions()
        }
        .fullScreenCover(item: $regionForPlanning) { region in
            RoutePlanningView(region: region)
        }
        .sheet(isPresented: $showingPeerReceive) {
            PeerReceiveView()
        }
        .sheet(item: $regionToSend) { region in
            PeerSendView(region: region)
        }
        .alert("Rename Region", isPresented: $showRenameAlert) {
            TextField("Region name", text: $renameText)
            Button("Cancel", role: .cancel) {
                regionToRename = nil
            }
            Button("Rename") {
                if let region = regionToRename,
                   !renameText.trimmingCharacters(in: .whitespaces).isEmpty {
                    do {
                        try storage.renameRegion(region, to: renameText.trimmingCharacters(in: .whitespaces))
                        watchConnectivity.sendAvailableRegions()
                    } catch {
                        regionError = error.localizedDescription
                    }
                }
                regionToRename = nil
            }
        } message: {
            Text("Enter a new name for this region.")
        }
        .alert(
            "Region Problem",
            isPresented: Binding(
                get: { regionError != nil },
                set: { if !$0 { regionError = nil } }
            )
        ) {
            Button("OK", role: .cancel) {}
        } message: {
            Text(regionError ?? "")
        }
    }

    /// Deletes regions at the given index offsets from the list.
    ///
    /// - Parameter offsets: The index positions of the regions to delete.
    private func deleteRegions(at offsets: IndexSet) {
        do {
            try storage.deleteRegions(at: offsets)
        } catch {
            regionError = error.localizedDescription
        }
    }

    /// Initiates a WatchConnectivity file transfer for the specified region.
    ///
    /// Sends the MBTiles file, routing database (if available), and all
    /// planned routes associated with this region to the paired Apple Watch.
    ///
    /// - Parameter region: The ``Region`` to transfer.
    private func transferToWatch(_ region: Region) {
        watchConnectivity.transferRegionWithRoutes(region, storage: storage)
    }
}

/// A single row in the downloaded regions list.
///
/// Shows region name, file size, tile count, zoom range, area covered, and a
/// transfer button (or transfer status icon if a transfer is in progress).
struct RegionRowView: View {
    /// The region displayed by this row.
    let region: Region

    /// Why the last attempt did not complete the region (``RegionStorage/completionProblems``),
    /// or `nil`.
    let completionProblem: String?

    /// Callback invoked when the user taps the transfer button.
    let onTransfer: () -> Void

    @EnvironmentObject var watchConnectivity: WatchConnectivityManager

    /// The current watch transfer status for this region, if any.
    private var transferStatus: WatchConnectivityManager.TransferStatus? {
        watchConnectivity.transferStatuses[region.id]
    }

    var body: some View {
        HStack {
            VStack(alignment: .leading, spacing: 4) {
                HStack {
                    Text(region.name)
                        .font(.headline)
                    Spacer()
                    if region.hasRoutingData {
                        Image(systemName: "arrow.triangle.turn.up.right.diamond.fill")
                            .foregroundStyle(.green)
                            .font(.caption)
                    }
                }

                HStack {
                    Label(region.fileSizeFormatted, systemImage: "externaldrive")
                    Spacer()
                    Label("\(region.tileCount) tiles", systemImage: "square.grid.3x3")
                }
                .font(.caption)
                .foregroundStyle(.secondary)

                Text("Zoom \(region.zoomLevels.lowerBound)-\(region.zoomLevels.upperBound) • \(String(format: "%.1f", region.areaCoveredKm2)) km²")
                    .font(.caption2)
                    .foregroundStyle(.tertiary)

                if let note = completionProblem ?? region.missingTilesNote {
                    Label(note, systemImage: "exclamationmark.triangle")
                        .font(.caption2)
                        .foregroundStyle(.orange)
                }
            }

            if let status = transferStatus {
                switch status {
                case .queued:
                    Image(systemName: "clock")
                        .foregroundStyle(.orange)
                case .completed:
                    Image(systemName: "checkmark.circle.fill")
                        .foregroundStyle(.green)
                case .failed:
                    Image(systemName: "exclamationmark.triangle.fill")
                        .foregroundStyle(.red)
                }
            } else {
                Button {
                    onTransfer()
                } label: {
                    Image(systemName: "arrow.up.to.line")
                        .font(.title3)
                }
                .buttonStyle(.borderless)
            }
        }
        .padding(.vertical, 4)
    }
}

// MARK: - Watch Sync View

/// Displays the Apple Watch connectivity status and transfer management interface.
///
/// Shows whether a watch is paired and reachable, provides a "Send All Regions" button,
/// and lists pending and completed file transfers with their status.
struct WatchSyncView: View {
    @EnvironmentObject var watchConnectivity: WatchConnectivityManager
    @ObservedObject private var storage = RegionStorage.shared

    var body: some View {
        NavigationStack {
            List {
                Section {
                    HStack {
                        Image(systemName: statusIcon)
                            .foregroundStyle(statusColor)
                            .font(.title2)

                        VStack(alignment: .leading) {
                            Text(statusTitle)
                                .font(.headline)
                            Text(statusSubtitle)
                                .font(.caption)
                                .foregroundStyle(.secondary)
                        }
                    }
                    .padding(.vertical, 8)
                } header: {
                    Text("Connection Status")
                }

                if watchConnectivity.isPaired && watchConnectivity.isWatchAppInstalled && !storage.regions.isEmpty {
                    Section {
                        Button {
                            watchConnectivity.syncAllRegionsToWatch()
                        } label: {
                            Label("Send All Regions to Watch", systemImage: "arrow.up.circle.fill")
                        }
                    }
                }

                Section {
                    if watchConnectivity.pendingTransfers.isEmpty && watchConnectivity.transferStatuses.isEmpty {
                        Text("No pending transfers")
                            .foregroundStyle(.secondary)
                    } else {
                        ForEach(watchConnectivity.pendingTransfers, id: \.self) { transfer in
                            HStack {
                                ProgressView()
                                Text("Transferring \(transfer.file.metadata?["name"] as? String ?? "file")...")
                                    .font(.caption)
                            }
                        }
                        ForEach(Array(watchConnectivity.transferStatuses), id: \.key) { regionId, status in
                            HStack {
                                switch status {
                                case .queued:
                                    Image(systemName: "clock")
                                        .foregroundStyle(.orange)
                                    Text("Queued")
                                        .font(.caption)
                                case .completed:
                                    Image(systemName: "checkmark.circle.fill")
                                        .foregroundStyle(.green)
                                    Text("Transfer complete")
                                        .font(.caption)
                                case .failed(let msg):
                                    Image(systemName: "exclamationmark.triangle.fill")
                                        .foregroundStyle(.red)
                                    Text("Failed: \(msg)")
                                        .font(.caption)
                                }
                            }
                        }
                    }
                } header: {
                    Text("Transfers")
                }
            }
            .navigationTitle("Apple Watch")
        }
    }

    /// SF Symbol name for the current watch connectivity state.
    private var statusIcon: String {
        if !watchConnectivity.isPaired { return "applewatch.slash" }
        if !watchConnectivity.isWatchAppInstalled { return "applewatch.slash" }
        if watchConnectivity.isReachable { return "applewatch.radiowaves.left.and.right" }
        return "applewatch"
    }

    /// Color representing the current connectivity state (green = connected, secondary = disconnected).
    private var statusColor: Color {
        if !watchConnectivity.isPaired || !watchConnectivity.isWatchAppInstalled { return .secondary }
        return .green
    }

    /// Human-readable title for the current watch state.
    private var statusTitle: String {
        if !watchConnectivity.isPaired { return "No Watch Paired" }
        if !watchConnectivity.isWatchAppInstalled { return "Watch App Not Installed" }
        return "Watch Ready"
    }

    /// Human-readable subtitle providing additional context about the watch state.
    private var statusSubtitle: String {
        if !watchConnectivity.isPaired { return "Pair an Apple Watch to sync maps" }
        if !watchConnectivity.isWatchAppInstalled { return "Install OpenHiker on your Apple Watch" }
        if watchConnectivity.isReachable { return "Watch app active" }
        return "Background transfers available"
    }
}

#Preview {
    ContentView()
        .environmentObject(WatchConnectivityManager.shared)
}
