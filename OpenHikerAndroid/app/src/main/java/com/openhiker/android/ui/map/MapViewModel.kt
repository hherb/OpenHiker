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

import android.content.Context
import android.util.Log
import androidx.datastore.core.DataStore
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.doublePreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.openhiker.android.data.repository.RegionRepository
import com.openhiker.android.data.repository.UserPreferencesRepository
import com.openhiker.android.data.repository.retryOnReadError
import com.openhiker.android.service.download.TileDownloadService
import com.openhiker.android.service.map.OfflineStyleGenerator
import com.openhiker.core.geo.BoundingBox
import com.openhiker.core.geo.TileRange
import com.openhiker.core.model.RegionDownloadProgress
import com.openhiker.core.model.RegionMetadata
import com.openhiker.core.model.TileServer
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import java.io.IOException
import javax.inject.Inject

/**
 * DataStore instance for persisting map camera position and preferences. A damaged file is
 * replaced by an empty one: it holds only the last camera position and tile source (#115).
 */
private val Context.mapDataStore: DataStore<Preferences> by preferencesDataStore(
    name = "map_preferences",
    corruptionHandler = ReplaceFileCorruptionHandler { e ->
        Log.e("MapVM", "The map preferences file was damaged; reset it", e)
        emptyPreferences()
    }
)

/**
 * Camera position state for the map view.
 *
 * @property latitude Camera center latitude in degrees.
 * @property longitude Camera center longitude in degrees.
 * @property zoom Camera zoom level (0 = world, 18 = street level).
 */
data class CameraState(
    val latitude: Double = DEFAULT_LATITUDE,
    val longitude: Double = DEFAULT_LONGITUDE,
    val zoom: Double = DEFAULT_ZOOM
) {
    companion object {
        /** Default latitude: Innsbruck, Austria (project origin). */
        const val DEFAULT_LATITUDE = 47.26
        /** Default longitude: Innsbruck, Austria. */
        const val DEFAULT_LONGITUDE = 11.39
        /** Default zoom level showing a hiking-scale area. */
        const val DEFAULT_ZOOM = 13.0
    }
}

/**
 * Represents the current map display mode.
 *
 * The map can show online tiles from a tile server or offline tiles
 * from a downloaded MBTiles region.
 */
sealed class MapMode {
    /** Online mode: tiles loaded from a remote tile server. */
    data class Online(val tileServer: TileServer) : MapMode()

    /** Offline mode: tiles loaded from a local MBTiles file. */
    data class Offline(val region: RegionMetadata, val mbtilesPath: String) : MapMode()
}

/**
 * ViewModel for the main map screen.
 *
 * Manages:
 * - Camera position persistence via Jetpack DataStore
 * - Tile source selection (online servers or offline regions)
 * - Online/offline mode switching
 * - Region boundary overlay data
 * - GPS location permission state
 *
 * Camera position is saved to DataStore whenever the user pans or zooms,
 * and restored when the app restarts. This matches the iOS behavior
 * of persisting map position via @AppStorage.
 */
@HiltViewModel
class MapViewModel @Inject constructor(
    @ApplicationContext private val context: Context,
    private val regionRepository: RegionRepository,
    private val userPreferencesRepository: UserPreferencesRepository,
    private val downloadService: TileDownloadService
) : ViewModel() {

    private val dataStore = context.mapDataStore

    private val _cameraState = MutableStateFlow(CameraState())
    /** Current camera position. */
    val cameraState: StateFlow<CameraState> = _cameraState.asStateFlow()

    private val _mapMode = MutableStateFlow<MapMode>(MapMode.Online(TileServer.OPEN_TOPO_MAP))
    /** Current map display mode (online or offline). */
    val mapMode: StateFlow<MapMode> = _mapMode.asStateFlow()

    private val _locationPermissionGranted = MutableStateFlow(false)
    /** Whether fine location permission is currently granted. */
    val locationPermissionGranted: StateFlow<Boolean> = _locationPermissionGranted.asStateFlow()

    private val _hasSavedPosition = MutableStateFlow(false)
    /** True if a camera position was previously saved (not a first launch). */
    val hasSavedPosition: StateFlow<Boolean> = _hasSavedPosition.asStateFlow()

    /** Observable list of all downloaded regions for boundary overlays. */
    val regions: StateFlow<List<RegionMetadata>> = regionRepository.regions
        .stateIn(viewModelScope, SharingStarted.Lazily, emptyList())

    init {
        viewModelScope.launch { restoreCameraPosition() }
        // For the region boundary overlays. The tile lookup reads the list itself on
        // first use, so this need not finish before the map asks for its first tiles.
        viewModelScope.launch { regionRepository.loadAll() }
        observeDefaultTileServer()
    }

    /**
     * Observes the default tile server preference and switches the map
     * mode when it changes (only in online mode).
     */
    private fun observeDefaultTileServer() {
        viewModelScope.launch {
            userPreferencesRepository.preferencesFlow.retryOnReadError().collect { prefs ->
                val currentMode = _mapMode.value
                if (currentMode is MapMode.Online) {
                    val preferred = TileServer.ALL.find { it.id == prefs.defaultTileServerId }
                    if (preferred != null && preferred.id != currentMode.tileServer.id) {
                        _mapMode.value = MapMode.Online(preferred)
                    }
                }
            }
        }
    }

    /**
     * Saves the current camera position to persistent DataStore.
     *
     * Called by the MapScreen when the user moves the map. Debouncing
     * is handled by the caller to avoid excessive writes.
     *
     * @param latitude Camera center latitude.
     * @param longitude Camera center longitude.
     * @param zoom Camera zoom level.
     */
    fun saveCameraPosition(latitude: Double, longitude: Double, zoom: Double) {
        _cameraState.value = CameraState(latitude, longitude, zoom)
        saveMapState { prefs ->
            prefs[KEY_LATITUDE] = latitude
            prefs[KEY_LONGITUDE] = longitude
            prefs[KEY_ZOOM] = zoom
        }
    }

    /**
     * Switches to a different online tile source.
     *
     * Updates the map mode and persists the selection in DataStore.
     *
     * @param server The tile server to switch to.
     */
    fun selectTileSource(server: TileServer) {
        _mapMode.value = MapMode.Online(server)
        saveMapState { prefs -> prefs[KEY_TILE_SOURCE] = server.id }
    }

    /**
     * Switches to offline mode for a specific downloaded region.
     *
     * Generates an offline MapLibre style JSON pointing to the region's
     * MBTiles file and centers the camera on the region.
     *
     * @param region The downloaded region to display.
     */
    fun selectOfflineRegion(region: RegionMetadata) {
        val mbtilesPath = regionRepository.mbtilesPath(region.id)
        _mapMode.value = MapMode.Offline(region, mbtilesPath)

        val center = region.boundingBox.center
        _cameraState.value = CameraState(
            latitude = center.latitude,
            longitude = center.longitude,
            zoom = region.minZoom.toDouble() + 1
        )
    }

    /**
     * Switches back to online browsing mode.
     */
    fun switchToOnlineMode() {
        val currentServer = when (val mode = _mapMode.value) {
            is MapMode.Online -> mode.tileServer
            is MapMode.Offline -> TileServer.OPEN_TOPO_MAP
        }
        _mapMode.value = MapMode.Online(currentServer)
    }

    /**
     * Updates the location permission state.
     *
     * @param granted Whether fine location permission is granted.
     */
    fun onLocationPermissionResult(granted: Boolean) {
        _locationPermissionGranted.value = granted
    }

    /**
     * Returns the MapLibre style for the current map mode.
     *
     * For online mode: a style that fetches tiles from the selected tile server.
     * For offline mode: a style that reads the selected region's MBTiles file.
     *
     * @param generation Counts the reloads of an online map. A new value makes
     *   MapLibre request every tile again; see [TileServer.mapStyleJson].
     * @return A MapLibre style document as a JSON string.
     */
    fun getStyleJson(generation: Int = 0): String {
        return when (val mode = _mapMode.value) {
            is MapMode.Online -> mode.tileServer.mapStyleJson(generation)
            is MapMode.Offline -> OfflineStyleGenerator.generateOfflineStyle(mode.mbtilesPath)
        }
    }

    /**
     * Returns GeoJSON for rendering all region boundaries as map overlays.
     *
     * @return A GeoJSON FeatureCollection string, or null if no regions exist.
     */
    fun getRegionBoundariesGeoJson(): String? {
        val regionList = regions.value
        if (regionList.isEmpty()) return null
        return OfflineStyleGenerator.generateBoundaryCollection(
            regionList.map { it.boundingBox }
        )
    }

    // MARK: - Region Download

    private val _showDownloadSheet = MutableStateFlow(false)
    /** Whether the download configuration sheet is showing. */
    val showDownloadSheet: StateFlow<Boolean> = _showDownloadSheet.asStateFlow()

    private val _downloadRegionName = MutableStateFlow("")
    /** User-entered name for the region to download. */
    val downloadRegionName: StateFlow<String> = _downloadRegionName.asStateFlow()

    private val _downloadMinZoom = MutableStateFlow(DEFAULT_DOWNLOAD_MIN_ZOOM)
    /** Minimum zoom level for download. */
    val downloadMinZoom: StateFlow<Int> = _downloadMinZoom.asStateFlow()

    private val _downloadMaxZoom = MutableStateFlow(DEFAULT_DOWNLOAD_MAX_ZOOM)
    /** Maximum zoom level for download. */
    val downloadMaxZoom: StateFlow<Int> = _downloadMaxZoom.asStateFlow()

    private val _downloadTileServer = MutableStateFlow(TileServer.OPEN_TOPO_MAP)
    /** Tile server for download. */
    val downloadTileServer: StateFlow<TileServer> = _downloadTileServer.asStateFlow()

    private val _visibleBounds = MutableStateFlow<BoundingBox?>(null)
    /** The currently visible map bounds, updated on camera idle. */
    val visibleBounds: StateFlow<BoundingBox?> = _visibleBounds.asStateFlow()

    /** Download progress from the tile download service. */
    val downloadProgress: StateFlow<RegionDownloadProgress?> = downloadService.progress
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(), null)

    /** Whether a download is currently in progress. */
    val isDownloading: StateFlow<Boolean> = downloadService.isDownloading
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(), false)

    private var downloadJob: Job? = null

    /**
     * Updates the currently visible map bounds.
     *
     * Called from MapScreen when the camera stops moving.
     *
     * @param bounds The visible geographic bounds.
     */
    fun updateVisibleBounds(bounds: BoundingBox) {
        _visibleBounds.value = bounds
    }

    /**
     * Opens the download configuration sheet with default values.
     *
     * Resets the region name, zoom levels, and tile server to defaults.
     * The tile server defaults to the current online tile source.
     */
    fun showDownloadSheet() {
        _downloadRegionName.value = ""
        _downloadMinZoom.value = DEFAULT_DOWNLOAD_MIN_ZOOM
        _downloadMaxZoom.value = DEFAULT_DOWNLOAD_MAX_ZOOM
        _downloadTileServer.value = when (val mode = _mapMode.value) {
            is MapMode.Online -> mode.tileServer
            is MapMode.Offline -> TileServer.OPEN_TOPO_MAP
        }
        _showDownloadSheet.value = true
    }

    /**
     * Dismisses the download configuration sheet.
     */
    fun dismissDownloadSheet() {
        _showDownloadSheet.value = false
    }

    /**
     * Updates the user-entered region name for download.
     *
     * @param name The new region name.
     */
    fun updateDownloadRegionName(name: String) {
        _downloadRegionName.value = name
    }

    /**
     * Updates the zoom level range for download.
     *
     * @param minZoom New minimum zoom level.
     * @param maxZoom New maximum zoom level.
     */
    fun updateDownloadZoomRange(minZoom: Int, maxZoom: Int) {
        _downloadMinZoom.value = minZoom
        _downloadMaxZoom.value = maxZoom
    }

    /**
     * Updates the tile server for download.
     *
     * @param server The tile server to use.
     */
    fun updateDownloadTileServer(server: TileServer) {
        _downloadTileServer.value = server
    }

    /**
     * Calculates the estimated tile count for the current download configuration.
     *
     * @return The estimated number of tiles, or 0 if no bounds are selected.
     */
    fun getEstimatedTileCount(): Int {
        val bounds = _visibleBounds.value ?: return 0
        return TileRange.estimateTileCount(
            bounds,
            _downloadMinZoom.value.._downloadMaxZoom.value
        )
    }

    /**
     * Starts downloading the currently visible map region.
     *
     * Delegates to [TileDownloadService] which handles rate limiting,
     * retry logic, progress reporting, and routing graph building.
     * After a successful download, switches to offline mode so the
     * downloaded tiles are displayed immediately.
     */
    fun startDownload() {
        val bounds = _visibleBounds.value ?: return
        val name = _downloadRegionName.value.ifBlank { "Region" }

        _showDownloadSheet.value = false

        downloadJob = viewModelScope.launch {
            val regionId = downloadService.downloadRegion(
                name = name,
                boundingBox = bounds,
                minZoom = _downloadMinZoom.value,
                maxZoom = _downloadMaxZoom.value,
                tileServer = _downloadTileServer.value
            )

            // Switch to offline mode for the newly downloaded region
            if (regionId != null) {
                val metadata = regions.value.find { it.id == regionId }
                if (metadata != null) {
                    selectOfflineRegion(metadata)
                }
            }
        }
    }

    /**
     * Cancels the current download.
     */
    fun cancelDownload() {
        downloadJob?.cancel()
        downloadJob = null
    }

    /**
     * Writes the map's own state (camera, tile source). A failed write is only logged: the map
     * keeps working and next time starts at the last position that was saved (#115).
     *
     * @param change The edit to apply.
     */
    private fun saveMapState(change: (MutablePreferences) -> Unit) {
        viewModelScope.launch {
            try {
                dataStore.edit(change)
            } catch (e: IOException) {
                Log.e(TAG, "Cannot save the map position", e)
            }
        }
    }

    /**
     * Restores camera position and tile source from DataStore. If they cannot be read, the map
     * starts at the defaults (#115).
     */
    private suspend fun restoreCameraPosition() {
        val prefs = try {
            dataStore.data.first()
        } catch (e: IOException) {
            Log.e(TAG, "Cannot read the saved map position", e)
            return
        }
        _cameraState.value = prefs.camera()
        _hasSavedPosition.value = prefs[KEY_LATITUDE] != null && prefs[KEY_LONGITUDE] != null

        val tileSourceId = prefs[KEY_TILE_SOURCE]
        if (tileSourceId != null) {
            val server = TileServer.ALL.find { it.id == tileSourceId }
            if (server != null) {
                _mapMode.value = MapMode.Online(server)
            }
        }
    }

    companion object {
        private const val TAG = "MapVM"
        private val KEY_LATITUDE = doublePreferencesKey("lastLatitude")
        private val KEY_LONGITUDE = doublePreferencesKey("lastLongitude")
        private val KEY_ZOOM = doublePreferencesKey("lastZoom")
        private val KEY_TILE_SOURCE = stringPreferencesKey("tileSourceId")

        /** The camera position in the stored preferences; the default where none is stored. */
        internal fun Preferences.camera() = CameraState(
            latitude = this[KEY_LATITUDE] ?: CameraState.DEFAULT_LATITUDE,
            longitude = this[KEY_LONGITUDE] ?: CameraState.DEFAULT_LONGITUDE,
            zoom = this[KEY_ZOOM] ?: CameraState.DEFAULT_ZOOM
        )

        /**
         * Reads where the main map was last, for another map to start there. The default
         * position if none was stored or it cannot be read.
         *
         * @param context Any context.
         */
        suspend fun savedCamera(context: Context): CameraState = try {
            context.mapDataStore.data.first().camera()
        } catch (e: IOException) {
            Log.e(TAG, "Cannot read the saved map position", e)
            CameraState()
        }

        /** Default minimum zoom level for region downloads. */
        private const val DEFAULT_DOWNLOAD_MIN_ZOOM = 12
        /** Default maximum zoom level for region downloads. */
        private const val DEFAULT_DOWNLOAD_MAX_ZOOM = 16
    }
}
