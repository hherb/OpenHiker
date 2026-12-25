/*
 * OpenHiker - Offline Hiking Navigation
 * Copyright (C) 2024 - 2026 Dr Horst Herb
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU Affero General Public License for more details.
 *
 * You should have received a copy of the GNU Affero General Public License
 * along with this program.  If not, see <https://www.gnu.org/licenses/>.
 */

package com.openhiker.android.ui.map

import android.annotation.SuppressLint
import android.content.Context
import android.location.LocationManager
import android.util.Log
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Explore
import androidx.compose.material.icons.filled.ExploreOff
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.MyLocation
import androidx.compose.material.icons.filled.Public
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.SmallFloatingActionButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.LifecycleEventObserver
import com.openhiker.android.ui.components.RequestLocationPermission
import com.openhiker.android.ui.components.TileSourceSelector
import com.openhiker.android.ui.components.hasLocationPermission
import com.openhiker.android.util.networkReturns
import com.openhiker.android.util.onlineStates
import com.openhiker.core.geo.BoundingBox
import com.openhiker.core.model.TileServer
import org.maplibre.android.MapLibre
import org.maplibre.android.camera.CameraPosition
import org.maplibre.android.camera.CameraUpdateFactory
import org.maplibre.android.geometry.LatLng
import org.maplibre.android.location.LocationComponentActivationOptions
import org.maplibre.android.location.engine.LocationEngineCallback
import org.maplibre.android.location.engine.LocationEngineResult
import org.maplibre.android.location.modes.CameraMode
import org.maplibre.android.location.modes.RenderMode
import org.maplibre.android.maps.MapLibreMap
import org.maplibre.android.maps.MapView
import org.maplibre.android.maps.Style
import org.maplibre.android.style.layers.FillLayer
import org.maplibre.android.style.layers.LineLayer
import org.maplibre.android.style.layers.PropertyFactory
import org.maplibre.android.style.sources.GeoJsonSource

/** Source ID for region boundary overlays. */
private const val BOUNDARY_SOURCE_ID = "region-boundaries"

/** Layer ID for region boundary fill. */
private const val BOUNDARY_FILL_LAYER_ID = "region-boundaries-fill"

/** Layer ID for region boundary stroke. */
private const val BOUNDARY_LINE_LAYER_ID = "region-boundaries-line"

/**
 * Main map display screen using MapLibre Native.
 *
 * Shows an interactive map with:
 * - Online tile sources (OpenTopoMap, CyclOSM, OSM Standard) or offline MBTiles
 * - GPS position overlay with compass heading (when permission granted)
 * - Region boundary indicators for downloaded areas
 * - Tile source selector dropdown
 * - Camera position persistence across app restarts
 *
 * The MapLibre MapView is wrapped in an [AndroidView] composable with
 * proper lifecycle management. Camera position changes are debounced
 * and persisted to DataStore.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MapScreen(
    viewModel: MapViewModel = hiltViewModel()
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current

    val cameraState by viewModel.cameraState.collectAsState()
    val mapMode by viewModel.mapMode.collectAsState()
    val locationGranted by viewModel.locationPermissionGranted.collectAsState()
    val regions by viewModel.regions.collectAsState()
    // Download state
    val showDownloadSheet by viewModel.showDownloadSheet.collectAsState()
    val downloadRegionName by viewModel.downloadRegionName.collectAsState()
    val downloadMinZoom by viewModel.downloadMinZoom.collectAsState()
    val downloadMaxZoom by viewModel.downloadMaxZoom.collectAsState()
    val downloadTileServer by viewModel.downloadTileServer.collectAsState()
    val visibleBounds by viewModel.visibleBounds.collectAsState()
    val downloadProgress by viewModel.downloadProgress.collectAsState()
    val isDownloading by viewModel.isDownloading.collectAsState()

    // Track whether we need to request location permission
    var shouldRequestPermission by remember { mutableStateOf(false) }

    // Whether the map follows the user's compass heading (heads-up) or stays north-up
    var isHeadingUp by remember { mutableStateOf(false) }

    // Track the MapLibreMap instance for programmatic control
    var mapLibreMap by remember { mutableStateOf<MapLibreMap?>(null) }

    // Whether we have already centered on the user's location (first launch only)
    var hasCenteredOnUser by remember { mutableStateOf(false) }

    // Whether the location component has been activated on the current style
    var locationComponentActive by remember { mutableStateOf(false) }

    // Initialize MapLibre
    LaunchedEffect(Unit) {
        MapLibre.getInstance(context)
        // Check if we already have location permission
        if (hasLocationPermission(context)) {
            viewModel.onLocationPermissionResult(true)
        } else {
            shouldRequestPermission = true
        }
    }

    // Request location permission if needed
    if (shouldRequestPermission) {
        RequestLocationPermission { granted ->
            viewModel.onLocationPermissionResult(granted)
            shouldRequestPermission = false
        }
    }

    // Create and remember the MapView
    val mapView = remember {
        MapView(context)
    }

    // Manage MapView lifecycle
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_CREATE -> mapView.onCreate(null)
                Lifecycle.Event.ON_START -> mapView.onStart()
                Lifecycle.Event.ON_RESUME -> mapView.onResume()
                Lifecycle.Event.ON_PAUSE -> mapView.onPause()
                Lifecycle.Event.ON_STOP -> mapView.onStop()
                Lifecycle.Event.ON_DESTROY -> mapView.onDestroy()
                else -> {}
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
        }
    }

    // Reload the style under a new source name, and with it every tile, each time the
    // network comes back: MapLibre does not ask again for a tile that failed without one.
    // An offline map does not use the network, so it is left alone.
    var tileReloads by remember { mutableIntStateOf(0) }
    LaunchedEffect(Unit) {
        onlineStates(context).networkReturns().collect {
            if (viewModel.mapMode.value is MapMode.Online) tileReloads++
        }
    }

    // Load style when map mode changes or the network comes back
    LaunchedEffect(mapMode, tileReloads) {
        // Reset location component state when style changes
        locationComponentActive = false
        val styleJson = viewModel.getStyleJson(tileReloads)
        mapView.getMapAsync { map ->
            val firstLoad = mapLibreMap == null
            mapLibreMap = map

            // Set initial camera position BEFORE loading style so it doesn't
            // override the async GPS centering triggered in the style callback.
            map.cameraPosition = CameraPosition.Builder()
                .target(LatLng(cameraState.latitude, cameraState.longitude))
                .zoom(cameraState.zoom)
                .build()

            map.setStyle(Style.Builder().fromJson(styleJson)) { style ->
                // Enable location component if permission is already granted
                if (locationGranted) {
                    enableLocationComponent(map, style, context, isHeadingUp)
                    locationComponentActive = true
                    // On first launch, center on user's GPS position
                    centerOnUserAtStartup(map, context, hasCenteredOnUser) {
                        hasCenteredOnUser = true
                    }
                }

                // Add region boundary overlays
                addBoundaryOverlays(style, viewModel.getRegionBoundariesGeoJson())
            }

            // Listen for camera changes to persist position and capture visible bounds.
            // Once per map: the listener outlives a style reload.
            if (firstLoad) map.addOnCameraIdleListener {
                val target = map.cameraPosition.target
                if (target != null) {
                    viewModel.saveCameraPosition(
                        latitude = target.latitude,
                        longitude = target.longitude,
                        zoom = map.cameraPosition.zoom
                    )

                    // Capture visible bounds for region download
                    val bounds = map.projection.visibleRegion.latLngBounds
                    viewModel.updateVisibleBounds(
                        BoundingBox(
                            north = bounds.latitudeNorth,
                            south = bounds.latitudeSouth,
                            east = bounds.longitudeEast,
                            west = bounds.longitudeWest
                        )
                    )
                }
            }
        }
    }

    // Enable location component when permission is granted after map is already loaded
    LaunchedEffect(locationGranted) {
        if (locationGranted && !locationComponentActive) {
            mapLibreMap?.let { map ->
                map.style?.let { style ->
                    enableLocationComponent(map, style, context, isHeadingUp)
                    locationComponentActive = true
                    // On first launch, center on user's GPS position
                    centerOnUserAtStartup(map, context, hasCenteredOnUser) {
                        hasCenteredOnUser = true
                    }
                }
            }
        }
    }

    // Update boundaries when regions change
    LaunchedEffect(regions) {
        mapLibreMap?.style?.let { style ->
            addBoundaryOverlays(style, viewModel.getRegionBoundariesGeoJson())
        }
    }

    Box(modifier = Modifier.fillMaxSize()) {
        // MapView fills the screen
        AndroidView(
            factory = { mapView },
            modifier = Modifier.fillMaxSize()
        )

        // Tile source selector (top-right)
        val currentServer = when (val mode = mapMode) {
            is MapMode.Online -> mode.tileServer
            is MapMode.Offline -> null
        }

        if (currentServer != null) {
            TileSourceSelector(
                currentServer = currentServer,
                onServerSelected = { server ->
                    viewModel.selectTileSource(server)
                },
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(8.dp)
            )
        }

        // Switch to online mode button (shown only in offline mode)
        if (mapMode is MapMode.Offline) {
            SmallFloatingActionButton(
                onClick = { viewModel.switchToOnlineMode() },
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(8.dp)
            ) {
                Icon(Icons.Default.Public, contentDescription = "Switch to online")
            }
        }

        // FABs column (bottom-right): download + my location
        Column(
            modifier = Modifier
                .align(Alignment.BottomEnd)
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            // Download visible region FAB (hidden during active download)
            if (!isDownloading) {
                SmallFloatingActionButton(
                    onClick = { viewModel.showDownloadSheet() }
                ) {
                    Icon(Icons.Default.Download, contentDescription = "Download visible region")
                }
            }

            // Compass toggle: heads-up (follow heading) vs north-up
            if (locationGranted) {
                SmallFloatingActionButton(
                    onClick = {
                        isHeadingUp = !isHeadingUp
                        mapLibreMap?.let { map ->
                            val component = map.locationComponent
                            if (component.isLocationComponentActivated) {
                                component.cameraMode = if (isHeadingUp) {
                                    CameraMode.TRACKING_COMPASS
                                } else {
                                    CameraMode.NONE
                                }
                            }
                        }
                    }
                ) {
                    Icon(
                        imageVector = if (isHeadingUp) Icons.Default.Explore else Icons.Default.ExploreOff,
                        contentDescription = if (isHeadingUp) "Switch to north-up" else "Switch to heads-up"
                    )
                }
            }

            // My Location FAB
            if (locationGranted) {
                FloatingActionButton(
                    onClick = {
                        mapLibreMap?.let { map ->
                            centerOnUserLocation(map, context)
                        }
                    }
                ) {
                    Icon(Icons.Default.MyLocation, contentDescription = "My location")
                }
            }
        }
    }

    // Download configuration bottom sheet
    if (showDownloadSheet || isDownloading) {
        ModalBottomSheet(
            onDismissRequest = {
                if (!isDownloading) {
                    viewModel.dismissDownloadSheet()
                }
            },
            sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
        ) {
            MapDownloadSheet(
                regionName = downloadRegionName,
                minZoom = downloadMinZoom,
                maxZoom = downloadMaxZoom,
                tileServer = downloadTileServer,
                visibleBounds = visibleBounds,
                downloadProgress = downloadProgress,
                isDownloading = isDownloading,
                onNameChanged = { viewModel.updateDownloadRegionName(it) },
                onZoomRangeChanged = { min, max -> viewModel.updateDownloadZoomRange(min, max) },
                onTileServerSelected = { viewModel.updateDownloadTileServer(it) },
                onDownloadClicked = { viewModel.startDownload() },
                onCancelDownload = { viewModel.cancelDownload() },
                onDismiss = { viewModel.dismissDownloadSheet() }
            )
        }
    }
}

/**
 * Enables the MapLibre location component for GPS position display.
 *
 * Activates the blue dot with compass heading arrow (COMPASS render mode).
 * In north-up mode the camera does not follow the user (NONE camera mode), to
 * avoid interrupting manual map browsing. In heads-up mode it keeps following the
 * compass, so a style reload does not switch heads-up off behind the user's back.
 *
 * This function is idempotent — calling it when the component is already
 * activated safely re-enables it without crashing.
 *
 * @param map The MapLibre map instance.
 * @param style The loaded map style.
 * @param context Android context for location permissions.
 * @param headingUp Whether the user has heads-up mode switched on.
 */
@SuppressLint("MissingPermission")
private fun enableLocationComponent(
    map: MapLibreMap,
    style: Style,
    context: android.content.Context,
    headingUp: Boolean
) {
    val locationComponent = map.locationComponent

    if (!locationComponent.isLocationComponentActivated) {
        val activationOptions = LocationComponentActivationOptions
            .builder(context, style)
            .build()
        locationComponent.activateLocationComponent(activationOptions)
    }

    locationComponent.isLocationComponentEnabled = true
    locationComponent.cameraMode =
        if (headingUp) CameraMode.TRACKING_COMPASS else CameraMode.NONE
    locationComponent.renderMode = RenderMode.COMPASS
}

/** Default zoom level when centering on user location. */
private const val USER_LOCATION_ZOOM = 14.0

/**
 * Centers the map on the user's GPS position once per app session.
 *
 * Called when the map style is loaded and location permission is granted.
 * Skips centering if we have already centered this session. Uses the
 * same multi-tier fallback as [centerOnUserLocation]: MapLibre cache →
 * MapLibre engine → system LocationManager cache → active GPS request.
 *
 * @param map The MapLibre map instance.
 * @param context Android context for accessing the system LocationManager.
 * @param alreadyCentered True if we have already centered on the user this session.
 * @param onCentered Callback invoked after centering is triggered.
 */
@SuppressLint("MissingPermission")
private fun centerOnUserAtStartup(
    map: MapLibreMap,
    context: Context,
    alreadyCentered: Boolean,
    onCentered: () -> Unit
) {
    if (alreadyCentered) return

    // Delegate to the shared centering logic which handles all fallbacks
    centerOnUserLocation(map, context)
    onCentered()
}

/**
 * Centers the map camera on the user's current GPS position.
 *
 * Uses a multi-tier fallback strategy:
 * 1. MapLibre location component's cached last known location (synchronous)
 * 2. MapLibre location engine async request
 * 3. Android system LocationManager's last known location (GPS or network)
 * 4. Active single GPS fix request if no cached location is available
 *
 * Does not require the MapLibre location component to be activated —
 * falls through to the system LocationManager directly when needed.
 *
 * @param map The MapLibre map instance.
 * @param context Android context for accessing the system LocationManager.
 */
@SuppressLint("MissingPermission")
private fun centerOnUserLocation(map: MapLibreMap, context: Context) {
    val locationComponent = map.locationComponent

    // Try MapLibre cached location first (only if component is active)
    if (locationComponent.isLocationComponentActivated) {
        val lastLocation = locationComponent.lastKnownLocation
        if (lastLocation != null) {
            map.animateCamera(
                CameraUpdateFactory.newLatLngZoom(
                    LatLng(lastLocation.latitude, lastLocation.longitude),
                    USER_LOCATION_ZOOM
                )
            )
            return
        }

        // Try MapLibre location engine async request
        val engine = locationComponent.locationEngine
        if (engine != null) {
            engine.getLastLocation(object : LocationEngineCallback<LocationEngineResult> {
                override fun onSuccess(result: LocationEngineResult?) {
                    val location = result?.lastLocation
                    if (location != null) {
                        map.animateCamera(
                            CameraUpdateFactory.newLatLngZoom(
                                LatLng(location.latitude, location.longitude),
                                USER_LOCATION_ZOOM
                            )
                        )
                    } else {
                        // Engine returned null — fall back to system LocationManager
                        centerFromSystemLocation(map, context)
                    }
                }

                override fun onFailure(exception: Exception) {
                    Log.w("MapScreen", "Could not get location for centering", exception)
                    centerFromSystemLocation(map, context)
                }
            })
            return
        }
    }

    // Location component not active or no engine — go straight to system
    centerFromSystemLocation(map, context)
}

/**
 * Centers the map using Android's system [LocationManager].
 *
 * Queries the last known GPS fix, then the network provider. If neither
 * has a cached location, requests a single active GPS fix.
 *
 * @param map The MapLibre map instance.
 * @param context Android context for accessing system services.
 */
@SuppressLint("MissingPermission")
private fun centerFromSystemLocation(map: MapLibreMap, context: Context) {
    val locationManager = context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager
    if (locationManager == null) {
        Log.w("MapScreen", "LocationManager unavailable")
        return
    }

    // Try cached locations from GPS and network providers
    val cachedLocation = locationManager.getLastKnownLocation(LocationManager.GPS_PROVIDER)
        ?: locationManager.getLastKnownLocation(LocationManager.NETWORK_PROVIDER)

    if (cachedLocation != null) {
        map.animateCamera(
            CameraUpdateFactory.newLatLngZoom(
                LatLng(cachedLocation.latitude, cachedLocation.longitude),
                USER_LOCATION_ZOOM
            )
        )
        return
    }

    // No cached location at all — request a single active GPS fix
    Log.d("MapScreen", "No cached location, requesting active GPS fix")
    val provider = when {
        locationManager.isProviderEnabled(LocationManager.GPS_PROVIDER) ->
            LocationManager.GPS_PROVIDER
        locationManager.isProviderEnabled(LocationManager.NETWORK_PROVIDER) ->
            LocationManager.NETWORK_PROVIDER
        else -> {
            Log.w("MapScreen", "No location providers enabled")
            return
        }
    }

    locationManager.requestSingleUpdate(
        provider,
        object : android.location.LocationListener {
            override fun onLocationChanged(location: android.location.Location) {
                map.animateCamera(
                    CameraUpdateFactory.newLatLngZoom(
                        LatLng(location.latitude, location.longitude),
                        USER_LOCATION_ZOOM
                    )
                )
            }
            @Deprecated("Required for API < 29")
            override fun onStatusChanged(provider: String?, status: Int, extras: android.os.Bundle?) {}
            override fun onProviderEnabled(provider: String) {}
            override fun onProviderDisabled(provider: String) {}
        },
        android.os.Looper.getMainLooper()
    )
}

/**
 * Adds or updates region boundary overlay layers on the map.
 *
 * Creates a GeoJSON source and two layers (fill + line) for rendering
 * downloaded region boundaries with semi-transparent blue fill and
 * solid blue stroke.
 *
 * @param style The loaded map style.
 * @param geoJson GeoJSON FeatureCollection string, or null to remove overlays.
 */
private fun addBoundaryOverlays(style: Style, geoJson: String?) {
    // Remove existing layers and source
    style.removeLayer(BOUNDARY_FILL_LAYER_ID)
    style.removeLayer(BOUNDARY_LINE_LAYER_ID)
    style.removeSource(BOUNDARY_SOURCE_ID)

    if (geoJson == null) return

    // Add GeoJSON source
    val source = GeoJsonSource(BOUNDARY_SOURCE_ID, geoJson)
    style.addSource(source)

    // Fill layer (semi-transparent blue)
    val fillLayer = FillLayer(BOUNDARY_FILL_LAYER_ID, BOUNDARY_SOURCE_ID).apply {
        setProperties(
            PropertyFactory.fillColor("#2196F3"),
            PropertyFactory.fillOpacity(0.1f)
        )
    }
    style.addLayer(fillLayer)

    // Line layer (solid blue stroke)
    val lineLayer = LineLayer(BOUNDARY_LINE_LAYER_ID, BOUNDARY_SOURCE_ID).apply {
        setProperties(
            PropertyFactory.lineColor("#2196F3"),
            PropertyFactory.lineWidth(3f)
        )
    }
    style.addLayer(lineLayer)
}
