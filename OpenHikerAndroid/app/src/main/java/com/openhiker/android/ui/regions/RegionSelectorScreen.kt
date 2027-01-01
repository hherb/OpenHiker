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

package com.openhiker.android.ui.regions

import android.graphics.PointF
import android.location.Geocoder
import android.util.Log
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.BottomSheetScaffold
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RangeSlider
import androidx.compose.material3.SheetValue
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TextField
import androidx.compose.material3.rememberBottomSheetScaffoldState
import androidx.compose.material3.rememberStandardBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.LifecycleEventObserver
import com.openhiker.android.service.location.Place
import com.openhiker.android.service.location.findPlaces
import com.openhiker.android.ui.components.TileSourceSelector
import com.openhiker.android.ui.map.CameraState
import com.openhiker.android.ui.map.MapViewModel
import com.openhiker.android.util.networkReturns
import com.openhiker.android.util.onlineStates
import com.openhiker.core.geo.BoundingBox
import com.openhiker.core.model.DownloadStatus
import com.openhiker.core.model.TileServer
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import org.maplibre.android.MapLibre
import org.maplibre.android.camera.CameraPosition
import org.maplibre.android.camera.CameraUpdateFactory
import org.maplibre.android.geometry.LatLng
import org.maplibre.android.geometry.LatLngBounds
import org.maplibre.android.maps.MapLibreMap
import org.maplibre.android.maps.MapView
import org.maplibre.android.maps.Style
import androidx.compose.ui.viewinterop.AndroidView
import java.io.IOException

/** Minimum selection size in dp before snapping to default region. */
private const val MIN_SELECTION_SIZE_DP = 50f

/** Fraction of visible map region used for default snap selection. */
private const val DEFAULT_SELECTION_FRACTION = 0.6

/** Greatest height of the list of places found, in dp. A longer list scrolls. */
private const val MAX_PLACE_LIST_HEIGHT_DP = 240

private const val TAG = "RegionSelector"

/**
 * Region selection screen with interactive map and drag-to-select.
 *
 * Displays a full-screen MapLibre map where the user can:
 * 1. Browse the map, which opens where the main map was last, or search for a place
 * 2. Tap "Select Area" and drag to draw a rectangle defining the download area
 * 3. Configure zoom range, region name and the tile server to download from
 * 4. View tile count estimate and start download
 * 5. Monitor download progress with cancel option
 *
 * The selection rectangle is drawn as a blue stroke with semi-transparent
 * blue fill, and stays on its place when the map is moved. While the user draws, areas
 * outside the selection get a dark overlay and the map does not move.
 * Small selections (< 50dp) snap to 60% of the visible map region.
 *
 * @param onNavigateBack Callback to navigate back when done.
 * @param viewModel The region selector ViewModel.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun RegionSelectorScreen(
    onNavigateBack: () -> Unit,
    viewModel: RegionSelectorViewModel = hiltViewModel()
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val density = LocalDensity.current

    val uiState by viewModel.uiState.collectAsState()
    val downloadProgress by viewModel.downloadProgress.collectAsState()
    val isDownloading by viewModel.isDownloading.collectAsState()

    // Whether the next drag draws a selection. Otherwise all gestures go to the map.
    var isSelecting by remember { mutableStateOf(false) }

    // Drag state for selection rectangle
    var dragStart by remember { mutableStateOf<Offset?>(null) }
    var dragEnd by remember { mutableStateOf<Offset?>(null) }

    // Also drops a half-drawn rectangle: the gesture handler goes away before it could do so
    fun stopSelecting() {
        isSelecting = false
        dragStart = null
        dragEnd = null
    }

    // Where this map was last; survives a rotation of the phone, which makes a new map
    var lastCamera by rememberSaveable { mutableStateOf<CameraPosition?>(null) }

    var mapLibreMap by remember { mutableStateOf<MapLibreMap?>(null) }
    // Counts the camera moves, so that the selection is drawn again after each
    var cameraMoves by remember { mutableIntStateOf(0) }

    // Initialize MapLibre
    LaunchedEffect(Unit) {
        MapLibre.getInstance(context)
    }

    val mapView = remember { MapView(context) }

    // Phones without Google services often have no geocoder
    val hasPlaceSearch = remember { Geocoder.isPresent() }

    // MapView lifecycle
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
    var tileReloads by remember { mutableIntStateOf(0) }
    LaunchedEffect(Unit) {
        onlineStates(context).networkReturns().collect { tileReloads++ }
    }

    // Set the map style, again each time the network comes back
    LaunchedEffect(tileReloads) {
        val styleJson = TileServer.OPEN_TOPO_MAP.mapStyleJson(tileReloads)
        val startCamera = lastCamera ?: MapViewModel.savedCamera(context).let {
            CameraPosition.Builder().target(LatLng(it.latitude, it.longitude)).zoom(it.zoom).build()
        }
        mapView.getMapAsync { map ->
            if (mapLibreMap == null) {
                map.cameraPosition = startCamera
                // An area is a box between two latitudes and two longitudes, so a rectangle on
                // the screen matches it only while north is up
                map.uiSettings.isRotateGesturesEnabled = false
                map.uiSettings.isTiltGesturesEnabled = false
                map.addOnCameraMoveListener { cameraMoves++ }
                map.addOnCameraIdleListener { lastCamera = map.cameraPosition }
            }
            mapLibreMap = map
            map.setStyle(Style.Builder().fromJson(styleJson))
        }
    }

    // Confirmation dialog
    if (uiState.showConfirmDialog) {
        AlertDialog(
            onDismissRequest = { viewModel.dismissConfirmDialog() },
            title = { Text("Download Region") },
            text = {
                Column {
                    Text("Name: ${uiState.regionName.ifBlank { "Region" }}")
                    Text("Tiles: ${uiState.estimatedTileCount}")
                    Text("Estimated size: ${uiState.estimatedSizeFormatted}")
                    Text("Zoom levels: ${uiState.minZoom} – ${uiState.maxZoom}")
                }
            },
            confirmButton = {
                Button(onClick = { viewModel.startDownload() }) {
                    Text("Download")
                }
            },
            dismissButton = {
                TextButton(onClick = { viewModel.dismissConfirmDialog() }) {
                    Text("Cancel")
                }
            }
        )
    }

    val scaffoldState = rememberBottomSheetScaffoldState(
        bottomSheetState = rememberStandardBottomSheetState(
            initialValue = SheetValue.PartiallyExpanded
        )
    )

    BottomSheetScaffold(
        scaffoldState = scaffoldState,
        sheetPeekHeight = 200.dp,
        sheetContent = {
            RegionSelectorSheet(
                uiState = uiState,
                downloadProgress = downloadProgress,
                isDownloading = isDownloading,
                isSelecting = isSelecting,
                onZoomRangeChanged = { min, max -> viewModel.updateZoomRange(min, max) },
                onNameChanged = { viewModel.updateRegionName(it) },
                onTileServerSelected = { viewModel.updateTileServer(it) },
                onDownloadClicked = {
                    stopSelecting()
                    viewModel.showConfirmDialog()
                },
                onCancelDownload = { viewModel.cancelDownload() },
                onNavigateBack = onNavigateBack
            )
        }
    ) { innerPadding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
        ) {
            // Map layer
            AndroidView(
                factory = { mapView },
                modifier = Modifier.fillMaxSize()
            )

            // Drag-to-select overlay. It has a gesture handler only while the user draws: even
            // an idle one would keep every gesture from the map below.
            val drawGesture = Modifier.pointerInput(Unit) {
                awaitEachGesture {
                    // Wait for first finger down
                    val down = awaitFirstDown(requireUnconsumed = false)
                    val startOffset = down.position
                    dragStart = startOffset
                    dragEnd = null
                    down.consume()

                    // Track drag moves until all pointers are lifted
                    var lastPosition = startOffset
                    do {
                        val event = awaitPointerEvent()
                        val current = event.changes.firstOrNull() ?: break
                        lastPosition = current.position
                        dragEnd = lastPosition
                        current.consume()
                    } while (event.changes.any { it.pressed })

                    // Finger up: finalize selection
                    val start = dragStart
                    if (start != null) {
                        val minSelectionPx = with(density) {
                            MIN_SELECTION_SIZE_DP.dp.toPx()
                        }
                        val width = kotlin.math.abs(lastPosition.x - start.x)
                        val height = kotlin.math.abs(lastPosition.y - start.y)

                        val map = mapLibreMap
                        if (map != null) {
                            if (width < minSelectionPx || height < minSelectionPx) {
                                // Snap to default: 60% of visible region
                                snapToDefaultSelection(map, viewModel)
                            } else {
                                // Convert screen rect to geographic bounds
                                convertSelectionToBounds(
                                    map, start, lastPosition, viewModel
                                )
                            }
                        }
                    }
                    stopSelecting()
                }
            }
            Canvas(
                modifier = Modifier.fillMaxSize().then(if (isSelecting) drawGesture else Modifier)
            ) {
                // Draw active drag rectangle
                val start = dragStart
                val end = dragEnd
                if (start != null && end != null) {
                    val rect = Rect(
                        left = minOf(start.x, end.x),
                        top = minOf(start.y, end.y),
                        right = maxOf(start.x, end.x),
                        bottom = maxOf(start.y, end.y)
                    )

                    // Dark overlay outside selection (30% opacity)
                    drawRect(
                        color = Color.Black.copy(alpha = 0.3f),
                        topLeft = Offset.Zero,
                        size = Size(size.width, rect.top)
                    )
                    drawRect(
                        color = Color.Black.copy(alpha = 0.3f),
                        topLeft = Offset(0f, rect.bottom),
                        size = Size(size.width, size.height - rect.bottom)
                    )
                    drawRect(
                        color = Color.Black.copy(alpha = 0.3f),
                        topLeft = Offset(0f, rect.top),
                        size = Size(rect.left, rect.height)
                    )
                    drawRect(
                        color = Color.Black.copy(alpha = 0.3f),
                        topLeft = Offset(rect.right, rect.top),
                        size = Size(size.width - rect.right, rect.height)
                    )

                    drawSelection(rect)
                } else {
                    if (isSelecting) drawRect(color = Color.Black.copy(alpha = 0.3f))

                    // The confirmed selection, wherever the camera shows it now
                    val map = mapLibreMap
                    val bounds = uiState.selectedBounds
                    if (cameraMoves >= 0 && map != null && bounds != null) {
                        val topLeft = map.projection.toScreenLocation(LatLng(bounds.north, bounds.west))
                        val bottomRight = map.projection.toScreenLocation(LatLng(bounds.south, bounds.east))
                        drawSelection(Rect(topLeft.x, topLeft.y, bottomRight.x, bottomRight.y))
                    }
                }
            }

            Column(
                modifier = Modifier.fillMaxWidth().padding(16.dp),
                horizontalAlignment = Alignment.End,
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                if (!isSelecting && hasPlaceSearch) {
                    PlaceSearchField(onPlaceSelected = { place ->
                        mapLibreMap?.animateCamera(
                            CameraUpdateFactory.newLatLngZoom(
                                LatLng(place.latitude, place.longitude), CameraState.DEFAULT_ZOOM
                            )
                        )
                    })
                }
                Button(
                    onClick = { if (isSelecting) stopSelecting() else isSelecting = true },
                    enabled = !isDownloading
                ) {
                    Text(if (isSelecting) "Cancel" else "Select Area")
                }
            }
        }
    }
}

/**
 * Search field for places, with the places found below it.
 *
 * @param onPlaceSelected Called with the place the user tapped. The list then closes.
 */
@Composable
private fun PlaceSearchField(onPlaceSelected: (Place) -> Unit) {
    val context = LocalContext.current
    val focusManager = LocalFocusManager.current
    val scope = rememberCoroutineScope()
    var query by rememberSaveable { mutableStateOf("") }
    var places by remember { mutableStateOf(emptyList<Place>()) }
    // Why no place is listed after a search, or that the search is running
    var message by remember { mutableStateOf<String?>(null) }
    var search by remember { mutableStateOf<Job?>(null) }

    fun startSearch() {
        if (query.isBlank()) return
        focusManager.clearFocus()
        search?.cancel()
        places = emptyList()
        message = "Searching\u2026"
        search = scope.launch {
            message = try {
                places = findPlaces(context, query.trim())
                if (places.isEmpty()) "No place found for \"${query.trim()}\"" else null
            } catch (e: IOException) {
                // The geocoder cannot be interrupted, so a cancelled search can still fail here
                ensureActive()
                Log.w(TAG, "The place search failed", e)
                "The search failed. Check the network connection and try again."
            }
        }
    }

    Card(modifier = Modifier.fillMaxWidth()) {
        TextField(
            value = query,
            onValueChange = {
                query = it
                search?.cancel()
                places = emptyList()
                message = null
            },
            placeholder = { Text("Search for a place") },
            trailingIcon = {
                IconButton(onClick = ::startSearch) {
                    Icon(Icons.Default.Search, contentDescription = "Search")
                }
            },
            singleLine = true,
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
            keyboardActions = KeyboardActions(onSearch = { startSearch() }),
            modifier = Modifier.fillMaxWidth()
        )
        message?.let { Text(text = it, modifier = Modifier.padding(16.dp)) }
        LazyColumn(modifier = Modifier.heightIn(max = MAX_PLACE_LIST_HEIGHT_DP.dp)) {
            items(places) { place ->
                Text(
                    text = place.name,
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable {
                            places = emptyList()
                            onPlaceSelected(place)
                        }
                        .padding(16.dp)
                )
            }
        }
    }
}

/**
 * Draws a selected area: a blue frame with a light blue fill.
 *
 * @param rect The area on the screen, in pixels.
 */
private fun DrawScope.drawSelection(rect: Rect) {
    drawRect(color = Color(0x1A2196F3), topLeft = rect.topLeft, size = rect.size)
    drawRect(
        color = Color(0xFF2196F3),
        topLeft = rect.topLeft,
        size = rect.size,
        style = Stroke(width = 3.dp.toPx())
    )
}

/**
 * Snaps the selection to 60% of the currently visible map region.
 *
 * Used when the user's drag selection is too small (< 50dp). See [defaultSelection].
 *
 * @param map The MapLibre map instance for projection.
 * @param viewModel The ViewModel to update with the computed bounds.
 */
private fun snapToDefaultSelection(
    map: MapLibreMap,
    viewModel: RegionSelectorViewModel
) {
    viewModel.updateBounds(defaultSelection(map.projection.visibleRegion.latLngBounds))
}

/**
 * The middle of the visible map: its bounds shrunk to [DEFAULT_SELECTION_FRACTION].
 *
 * @param visible The visible bounds. If 180° longitude is in view, MapLibre counts the
 *   longitudes on past it, so the middle may lie beyond 180° although it does not cross it.
 * @return The selected area, with its centre between -180° and 180°.
 */
internal fun defaultSelection(visible: LatLngBounds): BoundingBox {
    val center = LatLng(
        (visible.latitudeNorth + visible.latitudeSouth) / 2.0,
        (visible.longitudeEast + visible.longitudeWest) / 2.0
    ).wrap()
    val latSpan = (visible.latitudeNorth - visible.latitudeSouth) * DEFAULT_SELECTION_FRACTION
    val lonSpan = (visible.longitudeEast - visible.longitudeWest) * DEFAULT_SELECTION_FRACTION

    return BoundingBox(
        north = center.latitude + latSpan / 2,
        south = center.latitude - latSpan / 2,
        east = center.longitude + lonSpan / 2,
        west = center.longitude - lonSpan / 2
    )
}

/**
 * Converts a screen-space selection rectangle to geographic coordinates.
 *
 * Uses MapLibre's camera projection to convert the top-left and bottom-right
 * corners of the screen rectangle to latitude/longitude coordinates.
 *
 * @param map The MapLibre map instance for projection.
 * @param start Where the drag began, in screen pixels.
 * @param end Where the drag ended, in any direction from [start].
 * @param viewModel The ViewModel to update with the computed bounds.
 */
private fun convertSelectionToBounds(
    map: MapLibreMap,
    start: Offset,
    end: Offset,
    viewModel: RegionSelectorViewModel
) {
    val topLeft = PointF(minOf(start.x, end.x), minOf(start.y, end.y))
    val bottomRight = PointF(maxOf(start.x, end.x), maxOf(start.y, end.y))

    val nw = map.projection.fromScreenLocation(topLeft)
    val se = map.projection.fromScreenLocation(bottomRight)

    val bbox = BoundingBox(
        north = nw.latitude,
        south = se.latitude,
        east = se.longitude,
        west = nw.longitude
    )
    viewModel.updateBounds(bbox)
}

/**
 * Bottom sheet content for region selection configuration.
 *
 * Displays:
 * - Region name text field
 * - Zoom range slider (8-18)
 * - Tile count estimate and download size, or why the area cannot be downloaded
 * - Tile server selector
 * - Download/cancel buttons
 * - Download progress indicator
 */
@Composable
private fun RegionSelectorSheet(
    uiState: RegionSelectorUiState,
    downloadProgress: com.openhiker.core.model.RegionDownloadProgress?,
    isDownloading: Boolean,
    isSelecting: Boolean,
    onZoomRangeChanged: (Int, Int) -> Unit,
    onNameChanged: (String) -> Unit,
    onTileServerSelected: (TileServer) -> Unit,
    onDownloadClicked: () -> Unit,
    onCancelDownload: () -> Unit,
    onNavigateBack: () -> Unit
) {
    val downloadProblem = uiState.downloadProblem
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 8.dp)
    ) {
        // Header with close button
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = "Download Region",
                style = MaterialTheme.typography.titleLarge
            )
            IconButton(onClick = onNavigateBack) {
                Icon(Icons.Default.Close, contentDescription = "Close")
            }
        }

        Spacer(modifier = Modifier.height(8.dp))

        // Region name
        OutlinedTextField(
            value = uiState.regionName,
            onValueChange = onNameChanged,
            label = { Text("Region name") },
            placeholder = { Text("e.g., Innsbruck Alps") },
            modifier = Modifier.fillMaxWidth(),
            singleLine = true,
            enabled = !isDownloading
        )

        Spacer(modifier = Modifier.height(12.dp))

        // Zoom range slider
        Text(
            text = "Zoom levels: ${uiState.minZoom} – ${uiState.maxZoom}",
            style = MaterialTheme.typography.bodyMedium
        )
        RangeSlider(
            value = uiState.minZoom.toFloat()..uiState.maxZoom.toFloat(),
            onValueChange = { range ->
                onZoomRangeChanged(range.start.toInt(), range.endInclusive.toInt())
            },
            valueRange = 8f..18f,
            steps = 9,
            enabled = !isDownloading
        )

        Spacer(modifier = Modifier.height(8.dp))

        // Tile count and size estimate
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(
                text = when {
                    isSelecting -> "Drag on the map to draw the area"
                    downloadProblem != null -> downloadProblem
                    uiState.selectedBounds != null -> "${uiState.estimatedTileCount} tiles"
                    else -> "Tap Select Area to choose what to download"
                },
                style = MaterialTheme.typography.bodyMedium,
                color = if (downloadProblem != null && !isSelecting) {
                    MaterialTheme.colorScheme.error
                } else {
                    Color.Unspecified
                }
            )
            if (uiState.selectedBounds != null && downloadProblem == null) {
                Text(
                    text = "~${uiState.estimatedSizeFormatted}",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }

        Spacer(modifier = Modifier.height(8.dp))

        // Tile server selector
        TileSourceSelector(
            currentServer = uiState.tileServer,
            onServerSelected = onTileServerSelected
        )

        Spacer(modifier = Modifier.height(12.dp))

        // Download progress or download button
        if (isDownloading && downloadProgress != null) {
            Column {
                val statusText = when (downloadProgress.status) {
                    DownloadStatus.DOWNLOADING ->
                        "${downloadProgress.downloadedTiles}/${downloadProgress.totalTiles} tiles (z${downloadProgress.currentZoom})"
                    DownloadStatus.WAITING_FOR_SERVER ->
                        "The map server asked for a pause. Waiting\u2026 " +
                            "(${downloadProgress.downloadedTiles}/${downloadProgress.totalTiles} tiles)"
                    DownloadStatus.DOWNLOADING_TRAIL_DATA ->
                        "Downloading trail data\u2026"
                    DownloadStatus.DOWNLOADING_ELEVATION ->
                        "Downloading elevation data\u2026"
                    DownloadStatus.BUILDING_ROUTING_GRAPH ->
                        "Building routing graph\u2026"
                    else ->
                        "${downloadProgress.downloadedTiles}/${downloadProgress.totalTiles} tiles"
                }

                val showTileProgress = downloadProgress.status == DownloadStatus.DOWNLOADING
                if (showTileProgress) {
                    LinearProgressIndicator(
                        progress = { downloadProgress.progress.toFloat() },
                        modifier = Modifier.fillMaxWidth()
                    )
                } else {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                }
                Spacer(modifier = Modifier.height(4.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        text = statusText,
                        style = MaterialTheme.typography.bodySmall
                    )
                    if (showTileProgress) {
                        Text(
                            text = "${(downloadProgress.progress * 100).toInt()}%",
                            style = MaterialTheme.typography.bodySmall
                        )
                    }
                }
                Spacer(modifier = Modifier.height(8.dp))
                OutlinedButton(
                    onClick = onCancelDownload,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text("Cancel Download")
                }
            }
        } else if (downloadProgress?.isComplete == true) {
            Column {
                Text(
                    text = "Download complete!",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.primary
                )
                downloadProgress.missingTilesNote?.let { note ->
                    Text(
                        text = note,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error
                    )
                }
                Spacer(modifier = Modifier.height(8.dp))
                Button(
                    onClick = onNavigateBack,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text("Done")
                }
            }
        } else if (downloadProgress?.hasFailed == true) {
            val failMessage = (downloadProgress.status as? DownloadStatus.FAILED)?.message
                ?: "Unknown error"
            Column {
                Text(
                    text = "Download failed: $failMessage",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.error
                )
                Spacer(modifier = Modifier.height(8.dp))
                Button(
                    onClick = onDownloadClicked,
                    modifier = Modifier.fillMaxWidth(),
                    enabled = uiState.selectedBounds != null && downloadProblem == null
                ) {
                    Icon(Icons.Default.Download, contentDescription = null)
                    Spacer(modifier = Modifier.width(8.dp))
                    Text("Retry Download")
                }
            }
        } else {
            Button(
                onClick = onDownloadClicked,
                modifier = Modifier.fillMaxWidth(),
                enabled = uiState.selectedBounds != null && downloadProblem == null
            ) {
                Icon(Icons.Default.Download, contentDescription = null)
                Spacer(modifier = Modifier.width(8.dp))
                Text(if (downloadProblem == null) "Download ${uiState.estimatedTileCount} Tiles" else "Download")
            }
        }

        Spacer(modifier = Modifier.height(16.dp))
    }
}
