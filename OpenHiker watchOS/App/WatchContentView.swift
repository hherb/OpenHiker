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
import os

/// The root content view of the watchOS app.
///
/// Presents a vertically-paged tab interface with six tabs:
/// - **Stats**: Live hike health and distance dashboard (``HikeStatsDashboardView``)
/// - **Map**: The SpriteKit-based offline map with GPS overlay (``MapView``)
/// - **Routes**: List of planned routes for turn-by-turn navigation (``WatchPlannedRoutesView``)
/// - **Regions**: List of available offline map regions (``RegionsListView``)
/// - **Settings**: GPS mode and display preferences (``SettingsView``)
/// - **Minimalist Nav**: Battery-saving turn-by-turn guidance without map rendering (``MinimalistNavigationView``)
struct WatchContentView: View {
    @EnvironmentObject var locationManager: LocationManager
    @EnvironmentObject var connectivityManager: WatchConnectivityReceiver
    @EnvironmentObject var healthKitManager: HealthKitManager
    @EnvironmentObject var routeGuidance: RouteGuidance
    @EnvironmentObject var batteryMonitor: BatteryMonitor

    /// The currently selected tab index (0 = Stats, 1 = Map, 2 = Routes, 3 = Regions, 4 = Settings, 5 = Minimalist Nav).
    @State private var selectedTab = 1

    /// Whether to use the minimalist navigation view instead of the full map when starting navigation.
    @AppStorage("useMinimalistNavigation") private var useMinimalistNavigation = false

    /// Whether to record hikes as workouts in Apple Health.
    @AppStorage("recordWorkouts") private var recordWorkouts = true

    /// Whether the save hike sheet is currently displayed after stopping from low-battery view.
    @State private var showingSaveHike = false

    /// Whether an error alert is displayed.
    @State private var showError = false

    /// The error message for the alert.
    @State private var errorMessage = ""

    /// Logger for content view events.
    private static let logger = Logger(
        subsystem: "com.openhiker.watchos",
        category: "WatchContentView"
    )

    var body: some View {
        Group {
            if batteryMonitor.isLowBatteryMode && locationManager.isTracking {
                // Low-battery mode: replace entire UI with minimal tracking view
                LowBatteryTrackingView(onStopTracking: {
                    stopTrackingFromLowBattery()
                })
            } else {
                normalTabView
            }
        }
        .sheet(isPresented: $showingSaveHike) {
            SaveHikeSheet(regionId: nil) { saved in
                locationManager.trackPoints.removeAll()
                TrackRecoveryManager.clearRecoveryState()
                batteryMonitor.reset()
            }
        }
        .alert("Error", isPresented: $showError) {
            Button("OK", role: .cancel) {}
        } message: {
            Text(errorMessage)
        }
    }

    /// The normal multi-tab interface shown when battery is sufficient.
    private var normalTabView: some View {
        TabView(selection: $selectedTab) {
            // Hike Stats Dashboard (swipe down from map)
            HikeStatsDashboardView()
                .tag(0)

            // Map View
            MapView()
                .tag(1)

            // Planned Routes
            WatchPlannedRoutesView(onStartNavigation: { route in
                routeGuidance.start(route: route)
                selectedTab = useMinimalistNavigation ? 5 : 1
            })
            .tag(2)

            // Regions List
            RegionsListView()
                .tag(3)

            // Settings
            SettingsView()
                .tag(4)

            // Minimalist Navigation (battery-saving turn-by-turn view)
            MinimalistNavigationView(selectedTab: $selectedTab)
                .tag(5)
        }
        .tabViewStyle(.verticalPage)
    }

    /// Stops tracking from the low-battery view, ending the workout and presenting the save sheet.
    ///
    /// Handles HealthKit workout stop errors by surfacing them to the user via an alert,
    /// consistent with the error handling in ``MapView/toggleTracking()``.
    private func stopTrackingFromLowBattery() {
        locationManager.stopTracking()
        batteryMonitor.stopMonitoring()

        if healthKitManager.workoutActive {
            Task {
                let workout = await healthKitManager.stopWorkout(
                    totalDistance: locationManager.totalDistance,
                    elevationGain: locationManager.elevationGain
                )
                if workout == nil, let error = healthKitManager.healthKitError {
                    await MainActor.run {
                        errorMessage = error.localizedDescription
                        showError = true
                    }
                    Self.logger.error("HealthKit workout stop failed: \(error.localizedDescription)")
                }
            }
        }

        if !locationManager.trackPoints.isEmpty {
            showingSaveHike = true
        }
    }
}

// MARK: - Watch Planned Routes View

/// Displays a list of planned routes received from the iPhone.
///
/// Each route shows its name, distance, and estimated duration. Tapping a route
/// starts active turn-by-turn navigation and switches to the map tab. Routes
/// can be deleted with swipe-to-delete.
struct WatchPlannedRoutesView: View {
    @ObservedObject private var routeStore = PlannedRouteStore.shared
    @EnvironmentObject var routeGuidance: RouteGuidance

    /// Callback invoked when the user taps a route to start navigation.
    let onStartNavigation: (PlannedRoute) -> Void

    /// Route currently being renamed (triggers the rename sheet).
    @State private var routeToRename: PlannedRoute?

    /// Text field binding for the rename sheet.
    @State private var renameText = ""

    /// Whether the rename sheet is displayed.
    @State private var showRenameSheet = false

    /// Whether the rename error alert is displayed.
    @State private var showRenameError = false

    /// Whether the confirmation to delete unreadable route files is showing (#80).
    @State private var confirmingDeleteUnreadable = false

    /// Why deleting the unreadable route files failed; `nil` when it did not.
    @State private var deleteUnreadableError: String?

    /// The unreadable files the open confirmation names, taken when it opened, so a file
    /// that becomes unreadable meanwhile is never deleted unconfirmed (#104).
    @State private var filesToDelete: [URL] = []

    /// Whether to use metric units (km, m) or imperial (mi, ft).
    @AppStorage("useMetricUnits") private var useMetricUnits = true

    var body: some View {
        NavigationStack {
            Group {
                if routeStore.routes.isEmpty && routeStore.loadErrors.isEmpty {
                    VStack(spacing: 8) {
                        Image(systemName: "arrow.triangle.turn.up.right.diamond")
                            .font(.title2)
                            .foregroundStyle(.secondary)
                        Text("No Routes")
                            .font(.headline)
                        Text("Plan routes on your iPhone and send them here")
                            .font(.caption2)
                            .foregroundStyle(.secondary)
                            .multilineTextAlignment(.center)
                    }
                    .padding()
                } else {
                    routesList
                }
            }
            .navigationTitle("Routes")
            .onAppear {
                routeStore.loadAll()
            }
            .sheet(isPresented: $showRenameSheet) {
                RenameSheet(title: "Rename Route", name: $renameText) { newName in
                    if var route = routeToRename {
                        route.name = newName
                        route.modifiedAt = Date()
                        do {
                            try PlannedRouteStore.shared.save(route)
                            routeStore.loadAll()
                        } catch {
                            print("Failed to rename route: \(error.localizedDescription)")
                            showRenameError = true
                        }
                    }
                    routeToRename = nil
                }
            }
            .alert("Rename Failed", isPresented: $showRenameError) {
                Button("OK", role: .cancel) {}
            } message: {
                Text("Could not save the new name. Please try again.")
            }
        }
    }

    /// The scrollable list of planned routes.
    private var routesList: some View {
        List {
            // Active navigation stop button
            if routeGuidance.isNavigating {
                Button(role: .destructive) {
                    routeGuidance.stop()
                } label: {
                    Label("Stop Navigation", systemImage: "xmark.circle.fill")
                }
            }

            // Route files that could not be read (#75).
            if !routeStore.loadErrors.isEmpty {
                Section("Could not read") {
                    ForEach(routeStore.loadErrors, id: \.self) { message in
                        Label(message, systemImage: "exclamationmark.triangle.fill")
                            .font(.caption2)
                    }
                    if !routeStore.unreadableFiles.isEmpty {
                        Button("Delete Unreadable", role: .destructive) {
                            filesToDelete = routeStore.unreadableFiles
                            confirmingDeleteUnreadable = true
                        }
                    }
                }
                .confirmationDialog(
                    "Delete \(filesToDelete.count) unreadable route files?",
                    isPresented: $confirmingDeleteUnreadable,
                    titleVisibility: .visible
                ) {
                    // The watch does not sync with iCloud; send the route from the iPhone again.
                    Button("Delete", role: .destructive) {
                        do {
                            try routeStore.deleteUnreadableFiles(filesToDelete)
                        } catch {
                            deleteUnreadableError = error.localizedDescription
                        }
                    }
                } message: {
                    Text("This cannot be undone. Send the route from your iPhone again to get it back.")
                }
                .alert(
                    "Could Not Delete",
                    isPresented: Binding(
                        get: { deleteUnreadableError != nil },
                        set: { if !$0 { deleteUnreadableError = nil } }
                    )
                ) {
                    Button("OK", role: .cancel) {}
                } message: {
                    Text(deleteUnreadableError ?? "")
                }
            }

            ForEach(routeStore.routes) { route in
                Button {
                    onStartNavigation(route)
                } label: {
                    VStack(alignment: .leading, spacing: 4) {
                        Text(route.name)
                            .font(.headline)
                            .lineLimit(1)

                        HStack {
                            Label(HikeStatsFormatter.formatDistance(route.totalDistance, useMetric: useMetricUnits), systemImage: "ruler")
                            Spacer()
                            Label(route.formattedDuration, systemImage: "clock")
                        }
                        .font(.caption2)
                        .foregroundStyle(.secondary)
                    }
                }
                .swipeActions(edge: .trailing) {
                    Button {
                        routeToRename = route
                        renameText = route.name
                        showRenameSheet = true
                    } label: {
                        Label("Rename", systemImage: "pencil")
                    }
                    .tint(.blue)
                }
            }
            .onDelete(perform: deleteRoutes)
        }
    }

    /// Deletes planned routes at the given index offsets.
    ///
    /// - Parameter offsets: The index positions of the routes to delete.
    private func deleteRoutes(at offsets: IndexSet) {
        for index in offsets {
            let route = routeStore.routes[index]
            try? PlannedRouteStore.shared.delete(id: route.id)
        }
    }

}

// MARK: - Regions List View

/// Displays a list of offline map regions available on the watch.
///
/// Shows regions received from the iOS companion app via WatchConnectivity.
/// On appear, loads locally saved region metadata and merges it with
/// the regions already known from application context updates.
struct RegionsListView: View {
    @EnvironmentObject var connectivityManager: WatchConnectivityReceiver

    /// Region currently being renamed (triggers the rename sheet).
    @State private var regionToRename: RegionMetadata?

    /// Text field binding for the rename sheet.
    @State private var renameText = ""

    /// Whether the rename sheet is displayed.
    @State private var showRenameSheet = false

    var body: some View {
        NavigationStack {
            List {
                // The region list could not be read or saved (#125).
                let problems = [connectivityManager.regionListError, connectivityManager.regionSaveError]
                    .compactMap { $0 }
                if !problems.isEmpty {
                    Section("Region list problem") {
                        ForEach(problems, id: \.self) { message in
                            Label(message, systemImage: "exclamationmark.triangle.fill")
                                .font(.caption2)
                        }
                    }
                }

                if connectivityManager.availableRegions.isEmpty && connectivityManager.regionListError == nil {
                    Text("No offline maps")
                        .foregroundStyle(.secondary)
                        .frame(maxWidth: .infinity, alignment: .center)
                        .listRowBackground(Color.clear)
                } else {
                    ForEach(connectivityManager.availableRegions) { region in
                        VStack(alignment: .leading) {
                            Text(region.name)
                                .font(.headline)
                            Text("\(region.tileCount) tiles")
                                .font(.caption2)
                                .foregroundStyle(.secondary)
                        }
                        .swipeActions(edge: .trailing) {
                            Button {
                                regionToRename = region
                                renameText = region.name
                                showRenameSheet = true
                            } label: {
                                Label("Rename", systemImage: "pencil")
                            }
                            .tint(.blue)
                        }
                    }
                }
            }
            .navigationTitle("Regions")
        }
        .onAppear {
            // Load saved regions
            let savedRegions = connectivityManager.loadAllRegionMetadata()
            if connectivityManager.availableRegions.isEmpty && !savedRegions.isEmpty {
                connectivityManager.availableRegions = savedRegions
            }
        }
        .sheet(isPresented: $showRenameSheet) {
            RenameSheet(title: "Rename Region", name: $renameText) { newName in
                if let region = regionToRename {
                    connectivityManager.renameRegion(region.id, to: newName)
                }
                regionToRename = nil
            }
        }
    }
}

// MARK: - Settings View

/// Provides user-configurable settings for the watch app.
///
/// Currently supports:
/// - **GPS Accuracy**: High / Balanced / Low Power modes affecting battery life
/// - **Units**: Metric (km, m) or Imperial (mi, ft) for distance and elevation
/// - **Display**: Toggle scale bar and UV index overlay visibility
/// - **HealthKit**: Authorization status, authorize button, workout recording toggle
/// - **App info**: Version number
struct SettingsView: View {
    @EnvironmentObject var healthKitManager: HealthKitManager

    /// The GPS accuracy mode, persisted via `@AppStorage`.
    @AppStorage("gpsMode") private var gpsMode = "balanced"

    /// Whether to show the map scale bar, persisted via `@AppStorage`.
    @AppStorage("showScale") private var showScale = true

    /// Whether to show the UV index overlay on the map.
    @AppStorage("showUVIndex") private var showUVIndex = true

    /// Whether to use metric units (km, m) or imperial (mi, ft).
    @AppStorage("useMetricUnits") private var useMetricUnits = true

    /// Whether to record hikes as workouts in Apple Health.
    @AppStorage("recordWorkouts") private var recordWorkouts = true

    /// Whether to use the minimalist navigation view when starting navigation.
    @AppStorage("useMinimalistNavigation") private var useMinimalistNavigation = false

    /// Whether a HealthKit authorization request is in flight.
    @State private var isRequestingAuth = false

    var body: some View {
        NavigationStack {
            List {
                Section("GPS") {
                    Picker("Accuracy", selection: $gpsMode) {
                        Text("High").tag("high")
                        Text("Balanced").tag("balanced")
                        Text("Low Power").tag("lowpower")
                    }
                }

                Section("Units") {
                    Picker("System", selection: $useMetricUnits) {
                        Text("Metric").tag(true)
                        Text("Imperial").tag(false)
                    }
                }

                Section("Display") {
                    Toggle("Show Scale", isOn: $showScale)
                    Toggle("Show UV Index", isOn: $showUVIndex)
                }

                Section {
                    Toggle("Minimalist Nav", isOn: $useMinimalistNavigation)
                } header: {
                    Text("Navigation")
                } footer: {
                    Text("Shows only turn directions to save battery")
                }

                healthKitSection

                Section {
                    HStack {
                        Text("Version")
                        Spacer()
                        Text("1.0.0")
                            .foregroundStyle(.secondary)
                    }
                }
            }
            .navigationTitle("Settings")
        }
    }

    // MARK: - HealthKit Settings Section

    /// The HealthKit settings section showing authorization status and controls.
    ///
    /// Displays:
    /// - Authorization status (Authorized / Not Authorized)
    /// - An "Authorize" button when not yet authorized
    /// - A toggle for recording workouts to Apple Health
    /// - Any HealthKit errors
    private var healthKitSection: some View {
        Section("Health") {
            // Authorization status
            HStack {
                Text("HealthKit")
                Spacer()
                if healthKitManager.isAuthorized {
                    Text("Authorized")
                        .font(.caption2)
                        .foregroundStyle(.green)
                } else {
                    Text("Not Authorized")
                        .font(.caption2)
                        .foregroundStyle(.secondary)
                }
            }

            // Authorize button (only when not yet authorized)
            if !healthKitManager.isAuthorized {
                Button {
                    isRequestingAuth = true
                    Task {
                        do {
                            try await healthKitManager.requestAuthorization()
                        } catch {
                            print("HealthKit auth error: \(error.localizedDescription)")
                        }
                        isRequestingAuth = false
                    }
                } label: {
                    if isRequestingAuth {
                        ProgressView()
                    } else {
                        Text("Authorize HealthKit")
                    }
                }
                .disabled(isRequestingAuth)
            }

            // Workout recording toggle
            Toggle("Record Workouts", isOn: $recordWorkouts)

            // Error display
            if let error = healthKitManager.healthKitError {
                Text(error.localizedDescription)
                    .font(.caption2)
                    .foregroundStyle(.red)
            }
        }
    }
}

#Preview {
    WatchContentView()
        .environmentObject(LocationManager())
        .environmentObject(WatchConnectivityReceiver.shared)
        .environmentObject(HealthKitManager())
        .environmentObject(RouteGuidance())
        .environmentObject(UVIndexManager())
        .environmentObject(BatteryMonitor())
}
