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

/// macOS view for browsing and creating planned routes.
///
/// Displays planned routes in a list with name, distance, elevation, and duration.
/// Users can create new routes by selecting a downloaded region with routing data
/// and opening the interactive ``MacRoutePlanningView``.
///
/// Routes can also be imported from GPX files via the File > Import GPX menu command.
struct MacPlannedRoutesView: View {
    /// Reference to the shared planned route store for observation.
    @ObservedObject private var routeStore = PlannedRouteStore.shared

    /// Shared region storage to find regions with routing data.
    @ObservedObject private var regionStorage = RegionStorage.shared

    /// User preference for metric units.
    @AppStorage("useMetricUnits") private var useMetricUnits = true

    /// The selected region for route planning.
    @State private var selectedPlanningRegion: Region?

    /// The number of routes imported in the last GPX import.
    @State private var importCount = 0

    /// Whether the import success alert is shown.
    @State private var showImportSuccess = false

    /// Route currently being renamed (triggers the rename alert).
    @State private var routeToRename: PlannedRoute?

    /// Text field binding for the rename alert.
    @State private var renameText = ""

    /// Whether the rename alert is displayed.
    @State private var showRenameAlert = false

    /// Whether the confirmation to delete unreadable route files is showing (#80).
    @State private var confirmingDeleteUnreadable = false

    /// Why deleting the unreadable route files failed; `nil` when it did not.
    @State private var deleteUnreadableError: String?

    /// The unreadable files the open confirmation names, taken when it opened, so a file
    /// that becomes unreadable meanwhile is never deleted unconfirmed (#104).
    @State private var filesToDelete: [URL] = []

    var body: some View {
        Group {
            if let region = selectedPlanningRegion {
                MacRoutePlanningView(region: region, onDismiss: {
                    selectedPlanningRegion = nil
                })
            } else {
                routeListView
            }
        }
        .alert("GPX Imported", isPresented: $showImportSuccess) {
            Button("OK", role: .cancel) {}
        } message: {
            Text("\(importCount) route(s) imported successfully.")
        }
        .alert("Rename Route", isPresented: $showRenameAlert) {
            TextField("Route name", text: $renameText)
            Button("Cancel", role: .cancel) {
                routeToRename = nil
            }
            Button("Rename") {
                if var route = routeToRename,
                   !renameText.trimmingCharacters(in: .whitespaces).isEmpty {
                    route.name = renameText.trimmingCharacters(in: .whitespaces)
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

    /// The route list with toolbar, shown when no region is selected for planning.
    private var routeListView: some View {
        Group {
            if routeStore.routes.isEmpty && routeStore.loadErrors.isEmpty {
                ContentUnavailableView(
                    "No Planned Routes",
                    systemImage: "point.topleft.down.to.point.bottomright.curvepath",
                    description: Text("Create a route below or import a GPX file via File > Import GPX.")
                )
            } else {
                List(routeStore.routes) { route in
                    routeRow(route)
                        .contextMenu {
                            Button {
                                routeToRename = route
                                renameText = route.name
                                showRenameAlert = true
                            } label: {
                                Label("Rename", systemImage: "pencil")
                            }
                            Button("Send to iPhone via iCloud") {
                                Task {
                                    await CloudSyncManager.shared.performSync()
                                }
                            }
                            Divider()
                            Button("Delete", role: .destructive) {
                                do {
                                    try PlannedRouteStore.shared.delete(id: route.id)
                                } catch {
                                    print("Error deleting route: \(error.localizedDescription)")
                                }
                            }
                        }
                }
            }
        }
        // Route files that could not be read (#75); shown even when the list is empty.
        .safeAreaInset(edge: .top) {
            if !routeStore.loadErrors.isEmpty {
                VStack(alignment: .leading, spacing: 8) {
                    Label(
                        "Some planned routes could not be read:\n"
                            + routeStore.loadErrors.joined(separator: "\n"),
                        systemImage: "exclamationmark.triangle.fill"
                    )
                    if !routeStore.unreadableFiles.isEmpty {
                        Button("Delete Unreadable Files…", role: .destructive) {
                            filesToDelete = routeStore.unreadableFiles
                            confirmingDeleteUnreadable = true
                        }
                    }
                }
                .font(.footnote)
                .frame(maxWidth: .infinity, alignment: .leading)
                .padding()
                .background(.orange.opacity(0.15))
            }
        }
        .confirmationDialog(
            "Delete \(filesToDelete.count) unreadable route files?",
            isPresented: $confirmingDeleteUnreadable
        ) {
            Button("Delete", role: .destructive) {
                do {
                    try routeStore.deleteUnreadableFiles(filesToDelete)
                } catch {
                    deleteUnreadableError = error.localizedDescription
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
            isPresented: Binding(
                get: { deleteUnreadableError != nil },
                set: { if !$0 { deleteUnreadableError = nil } }
            )
        ) {
            Button("OK", role: .cancel) {}
        } message: {
            Text(deleteUnreadableError ?? "")
        }
        .navigationTitle("Planned Routes")
        .toolbar {
            ToolbarItemGroup {
                Menu {
                    let routableRegions = regionStorage.regions.filter(\.hasRoutingData)
                    if routableRegions.isEmpty {
                        Text(regionStorage.loadError ?? "Download a region with routing data first")
                    } else {
                        ForEach(routableRegions) { region in
                            Button(region.name) {
                                selectedPlanningRegion = region
                            }
                        }
                    }
                } label: {
                    Label("Plan Route", systemImage: "plus")
                }
                .help("Plan a new route on a downloaded region")

                Button {
                    Task { @MainActor in
                        let count = await GPXImportHandler.presentImportPanel()
                        if count > 0 {
                            routeStore.loadAll()
                            importCount = count
                            showImportSuccess = true
                        }
                    }
                } label: {
                    Image(systemName: "square.and.arrow.down")
                }
                .help("Import GPX file")

                Button {
                    routeStore.loadAll()
                } label: {
                    Image(systemName: "arrow.clockwise")
                }
                .help("Refresh route list")
            }
        }
    }

    /// A single row in the planned routes list.
    private func routeRow(_ route: PlannedRoute) -> some View {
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
                    HikeStatsFormatter.formatDistance(route.totalDistance, useMetric: useMetricUnits),
                    systemImage: "ruler"
                )
                Spacer()
                Label(route.formattedDuration, systemImage: "clock")
                Spacer()
                Label(
                    "+\(HikeStatsFormatter.formatElevation(route.elevationGain, useMetric: useMetricUnits))",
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
}
