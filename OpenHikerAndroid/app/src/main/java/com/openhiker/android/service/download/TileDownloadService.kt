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

package com.openhiker.android.service.download

import android.util.Log
import com.openhiker.android.data.db.tiles.WritableTileStore
import com.openhiker.android.data.repository.RegionRepository
import com.openhiker.android.di.TileDownloadClient
import com.openhiker.android.service.osm.OSMDataDownloader
import com.openhiker.android.service.routing.RoutingGraphBuilder
import com.openhiker.android.util.mapConcurrently
import com.openhiker.core.geo.BoundingBox
import com.openhiker.core.geo.TileCoordinate
import com.openhiker.core.geo.TileRange
import com.openhiker.core.model.DownloadStatus
import com.openhiker.core.model.RegionDownloadProgress
import com.openhiker.core.model.RegionMetadata
import com.openhiker.core.model.TileServer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.CacheControl
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.File
import java.io.IOException
import kotlin.coroutines.resumeWithException
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

/**
 * How many tiles [collectTiles] stored and how many it had to leave out.
 *
 * @property stored Tiles handed on to be written to the region.
 * @property failed Tiles the device did not have and the server did not deliver.
 */
internal data class TileCollection(val stored: Int, val failed: Int)

/**
 * Gathers a region's tiles in two passes and hands them on in batches.
 *
 * Pass 1 takes the tiles the device already has ([localTile]). No request leaves the
 * device, so there is no rate limit. Pass 2 fetches the rest with [fetchTile], several
 * at a time and rate limited (see [mapConcurrently]). A tile that neither pass delivers
 * is left out of the region and counted.
 *
 * @param tiles Every tile of the region.
 * @param localTile Returns a tile without using the network, or null if the device
 *   does not have it.
 * @param fetchTile Fetches a tile from the server, or returns null if it cannot be had.
 * @param maxInFlight Maximum number of [fetchTile] calls running at the same time.
 * @param startIntervalMs Minimum time in milliseconds between two [fetchTile] starts.
 * @param batchSize Number of tiles handed to [writeBatch] at a time; the last batch
 *   may be smaller.
 * @param writeBatch Stores one batch. The list is reused once the call returns, so it
 *   must not be kept. Only ever called from the collecting coroutine.
 * @param onTileStored Called for each tile taken, with the tile and the number of
 *   tiles taken so far.
 * @return The number of tiles stored and the number left out.
 */
internal suspend fun collectTiles(
    tiles: List<TileCoordinate>,
    localTile: suspend (TileCoordinate) -> ByteArray?,
    fetchTile: suspend (TileCoordinate) -> ByteArray?,
    maxInFlight: Int,
    startIntervalMs: Long,
    batchSize: Int,
    writeBatch: (List<Pair<TileCoordinate, ByteArray>>) -> Unit,
    onTileStored: (tile: TileCoordinate, stored: Int) -> Unit
): TileCollection {
    var stored = 0
    val pending = ArrayList<Pair<TileCoordinate, ByteArray>>(batchSize)

    fun add(tile: TileCoordinate, data: ByteArray) {
        pending += tile to data
        if (pending.size >= batchSize) {
            writeBatch(pending)
            pending.clear()
        }
        stored++
        onTileStored(tile, stored)
    }

    // Pass 1: tiles the device already has (another downloaded region, or the cache
    // that browsing fills).
    val missing = tiles.filter { tile ->
        currentCoroutineContext().ensureActive()
        val data = localTile(tile)
        if (data != null) add(tile, data)
        data == null
    }

    // Pass 2: the rest, fetched from the server in parallel and rate limited.
    var failed = 0
    mapConcurrently(missing, maxInFlight, startIntervalMs, fetchTile)
        .collect { (tile, data) -> if (data != null) add(tile, data) else failed++ }

    // The tiles left over from the final, partial batch
    if (pending.isNotEmpty()) writeBatch(pending)
    return TileCollection(stored, failed)
}

/**
 * Adds a finished region to the region list and reports the download as complete.
 *
 * A cancel cannot interrupt this step. [save] switches to another dispatcher, and such
 * a call throws `CancellationException` when the download was cancelled meanwhile, even
 * though the list was already written. The download would then delete the files of a
 * region that is on the list (#129). A cancel that arrives here is too late: the region
 * stays, with its files.
 *
 * @param save Adds the region to the stored list; throws if it cannot.
 * @param reportCompleted Publishes the "completed" progress. Not called if [save] throws.
 */
internal suspend fun listFinishedRegion(save: suspend () -> Unit, reportCompleted: () -> Unit) =
    withContext(NonCancellable) {
        save()
        reportCompleted()
    }

/**
 * Service for downloading map tiles from a tile server into an MBTiles database.
 *
 * Downloads tiles in parallel with rate limiting to comply with OSM tile usage
 * policy. Supports cancellation, exponential backoff retry, and real-time
 * progress reporting via [StateFlow].
 *
 * Key design decisions:
 * - Local first: tiles already on the device (a downloaded region of the same
 *   tile server, or the cache that map browsing fills) are taken without a
 *   request and without the rate limit; only the rest goes to the server
 * - Concurrency: as many requests in flight as the tile HTTP client allows
 *   (see [mapConcurrently]), because tile servers take about a second per tile
 * - Rate limiting: a new tile is handed to the HTTP client at most every 50ms to
 *   respect OSM policy; retries are spaced by their backoff instead
 * - Batch processing: Writes to the database every [TILES_PER_BATCH] tiles, each
 *   batch in one transaction that never spans a suspension
 * - Retry: [MAX_RETRY_ATTEMPTS] attempts, waiting 2s, 4s and 8s between them
 * - Missing tiles: a tile that fails every attempt is left out, logged and counted;
 *   a download that gets no tile at all fails
 * - Subdomain distribution: Deterministic hash for HTTP cache coherence
 */
@Singleton
class TileDownloadService @Inject constructor(
    @TileDownloadClient private val httpClient: OkHttpClient,
    private val regionRepository: RegionRepository,
    private val osmDataDownloader: OSMDataDownloader,
    private val routingGraphBuilder: RoutingGraphBuilder
) {

    private val _progress = MutableStateFlow<RegionDownloadProgress?>(null)

    /** Observable download progress. Null when no download is active. */
    val progress: StateFlow<RegionDownloadProgress?> = _progress.asStateFlow()

    private val _isDownloading = MutableStateFlow(false)

    /** Whether a download is currently in progress. */
    val isDownloading: StateFlow<Boolean> = _isDownloading.asStateFlow()

    /**
     * Downloads all tiles for a region and saves them to an MBTiles file.
     *
     * Creates a new MBTiles database at the region's file path, downloads
     * all tiles within the bounding box across the specified zoom levels,
     * and saves the region metadata on completion.
     *
     * Fails before any tile is fetched if the region list cannot be read, and fails if
     * the finished region cannot be added to the list. The region's files are removed in
     * both cases, and when the download is cancelled. A cancel that arrives while the
     * finished region is being added to the list comes too late: the region is kept (see
     * [listFinishedRegion]).
     *
     * @param name Display name for the region.
     * @param boundingBox Geographic extent to download.
     * @param minZoom Minimum zoom level to download (inclusive).
     * @param maxZoom Maximum zoom level to download (inclusive).
     * @param tileServer The tile server to download from.
     * @return The ID of the newly created region, or null if download failed.
     */
    suspend fun downloadRegion(
        name: String,
        boundingBox: BoundingBox,
        minZoom: Int,
        maxZoom: Int,
        tileServer: TileServer
    ): String? = withContext(Dispatchers.IO) {
        val regionId = UUID.randomUUID().toString()
        val mbtilesPath = regionRepository.mbtilesPath(regionId)

        _isDownloading.value = true

        val store = WritableTileStore(mbtilesPath)
        try {
            // Fail before any tile is fetched if the region list cannot be read: save()
            // would refuse to add the finished region
            regionRepository.loadAll()
            regionRepository.loadError.value?.let { throw IOException(it) }

            store.create(name, boundingBox, minZoom, maxZoom, tileServer.id)

            val allTiles = mutableListOf<TileCoordinate>()
            for (zoom in minZoom..maxZoom) {
                val range = TileRange.fromBoundingBox(boundingBox, zoom)
                allTiles.addAll(range.allTiles())
            }
            val totalTiles = allTiles.size

            _progress.value = RegionDownloadProgress(
                regionId = regionId,
                totalTiles = totalTiles,
                downloadedTiles = 0,
                currentZoom = minZoom,
                status = DownloadStatus.DOWNLOADING
            )

            // Batches are written and progress is reported from this coroutine only, so
            // the store has a single writer.
            val (downloadedCount, failedCount) = collectTiles(
                tiles = allTiles,
                localTile = { tile -> localTile(tile, tileServer) },
                fetchTile = { tile -> downloadTileWithRetry(tile, tileServer) },
                maxInFlight = httpClient.dispatcher.maxRequests,
                startIntervalMs = RATE_LIMIT_DELAY_MS,
                batchSize = TILES_PER_BATCH,
                writeBatch = store::insertTiles,
                onTileStored = { tile, stored ->
                    _progress.value = RegionDownloadProgress(
                        regionId = regionId,
                        totalTiles = totalTiles,
                        downloadedTiles = stored,
                        currentZoom = tile.z,
                        status = DownloadStatus.DOWNLOADING
                    )
                }
            )

            store.close()

            if (failedCount > 0) {
                Log.w(TAG, "Region $regionId: $failedCount of $totalTiles tiles could not be downloaded")
            }
            if (downloadedCount == 0) {
                throw IOException("None of the $totalTiles map tiles could be downloaded")
            }

            // Build routing graph (OSM trail data + elevation + routing database)
            val routingDataBuilt = buildRoutingGraph(
                regionId = regionId,
                boundingBox = boundingBox,
                totalTiles = totalTiles,
                downloadedTiles = downloadedCount
            )

            // Save region metadata
            val metadata = RegionMetadata(
                id = regionId,
                name = name,
                boundingBox = boundingBox,
                minZoom = minZoom,
                maxZoom = maxZoom,
                tileCount = downloadedCount,
                hasRoutingData = routingDataBuilt
            )
            // The last point at which a cancel still removes the region
            currentCoroutineContext().ensureActive()
            listFinishedRegion(
                save = { regionRepository.save(metadata) },
                reportCompleted = {
                    _progress.value = RegionDownloadProgress(
                        regionId = regionId,
                        totalTiles = totalTiles,
                        downloadedTiles = downloadedCount,
                        currentZoom = maxZoom,
                        status = DownloadStatus.COMPLETED
                    )
                }
            )

            regionId
        } catch (e: CancellationException) {
            // Cancelled before the region was listed (listFinishedRegion cannot be
            // cancelled): nothing lists the partial files, so remove them
            store.close()
            File(mbtilesPath).delete()
            File(regionRepository.routingDbPath(regionId)).delete()
            _progress.value = null
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "Region download $regionId failed", e)
            // Remove the partial files, as on cancellation: nothing lists them
            runCatching { store.close() }
            File(mbtilesPath).delete()
            File(regionRepository.routingDbPath(regionId)).delete()

            _progress.value = RegionDownloadProgress(
                regionId = regionId,
                totalTiles = 0,
                downloadedTiles = 0,
                currentZoom = minZoom,
                status = DownloadStatus.FAILED(e.message ?: "Unknown download error")
            )
            null
        } finally {
            _isDownloading.value = false
        }
    }

    /**
     * Returns a tile without using the network, if the device already has it.
     *
     * The tile HTTP client answers an only-if-cached request from a downloaded
     * region of the same tile server or from its disk cache, and with 504 when it
     * has neither. A cached tile past its lifetime counts as missing, so the region
     * gets a fresh copy from the server instead (unless the server then fails: see
     * [downloadTileWithRetry]).
     *
     * @param tile The tile coordinate wanted.
     * @param server The tile server configuration.
     * @return The tile image data, or null if it must be fetched from the server.
     */
    private suspend fun localTile(tile: TileCoordinate, server: TileServer): ByteArray? =
        try {
            val request = Request.Builder()
                .url(server.buildTileUrl(tile.x, tile.y, tile.z))
                .cacheControl(ONLY_IF_CACHED)
                .build()

            executeAsync(httpClient.newCall(request)).use { response ->
                val data = if (response.isSuccessful) response.body?.bytes() else null
                data?.takeIf { it.isNotEmpty() }
            }
        } catch (e: IOException) {
            Log.w(TAG, "Local lookup of tile $tile failed, fetching it instead: ${e.message}")
            null
        }

    /**
     * Downloads a single tile with exponential backoff retry.
     *
     * Uses OkHttp's async [Call.enqueue] wrapped in [suspendCancellableCoroutine]
     * so the coroutine doesn't block an IO dispatcher thread while waiting for the
     * network response. The OkHttp call is cancelled if the coroutine is cancelled.
     *
     * Attempts the download up to [MAX_RETRY_ATTEMPTS] times, waiting 2s, 4s and 8s
     * between the attempts. An empty answer counts as a failure. When the attempts
     * run out, the last failure is logged.
     *
     * If the server fails but the tile HTTP client still has an expired copy of the
     * tile, the client answers with that copy and it is stored: an old tile is better
     * in an offline region than a hole.
     *
     * @param tile The tile coordinate to download.
     * @param server The tile server configuration.
     * @return The tile image data, or null if all attempts failed.
     */
    private suspend fun downloadTileWithRetry(
        tile: TileCoordinate,
        server: TileServer
    ): ByteArray? {
        val url = server.buildTileUrl(tile.x, tile.y, tile.z)
        var lastFailure = ""

        repeat(MAX_RETRY_ATTEMPTS) { attempt ->
            try {
                val request = Request.Builder()
                    .url(url)
                    .build()

                executeAsync(httpClient.newCall(request)).use { response ->
                    if (response.isSuccessful) {
                        val data = response.body?.bytes()
                        if (data != null && data.isNotEmpty()) return data
                        lastFailure = "empty tile"
                    } else {
                        lastFailure = "HTTP ${response.code}"
                    }
                }
            } catch (e: IOException) {
                lastFailure = e.toString()
            }

            if (attempt < MAX_RETRY_ATTEMPTS - 1) {
                val backoffMs = INITIAL_BACKOFF_MS * (1L shl attempt)
                delay(backoffMs)
            }
        }
        Log.w(TAG, "Tile $tile could not be downloaded: $lastFailure")
        return null
    }

    /**
     * Downloads OSM trail data and builds a routing graph for the region.
     *
     * Called after tile download completes. Downloads trail data from the
     * Overpass API, then builds the routing graph (with elevation lookup).
     * If routing build fails, the error is logged but the download is not
     * considered failed — the user still gets their map tiles.
     *
     * @param regionId The UUID of the region being downloaded.
     * @param boundingBox The geographic area for trail data and routing.
     * @param totalTiles Total tile count for progress reporting.
     * @param downloadedTiles Downloaded tile count for progress reporting.
     * @return `true` if the routing graph was built successfully, `false` otherwise.
     */
    private suspend fun buildRoutingGraph(
        regionId: String,
        boundingBox: BoundingBox,
        totalTiles: Int,
        downloadedTiles: Int
    ): Boolean {
        val routingDbPath = regionRepository.routingDbPath(regionId)

        try {
            // Step 1: Download and parse OSM trail data
            _progress.value = RegionDownloadProgress(
                regionId = regionId,
                totalTiles = totalTiles,
                downloadedTiles = downloadedTiles,
                currentZoom = 0,
                status = DownloadStatus.DOWNLOADING_TRAIL_DATA
            )

            val osmData = osmDataDownloader.download(boundingBox, regionId)

            // Step 2: Build routing graph (elevation is fetched internally by the builder)
            _progress.value = RegionDownloadProgress(
                regionId = regionId,
                totalTiles = totalTiles,
                downloadedTiles = downloadedTiles,
                currentZoom = 0,
                status = DownloadStatus.BUILDING_ROUTING_GRAPH
            )

            routingGraphBuilder.buildGraph(
                osmData = osmData,
                outputPath = routingDbPath,
                regionId = regionId
            )

            Log.d(TAG, "Routing graph built successfully for region $regionId")
            return true
        } catch (e: CancellationException) {
            File(routingDbPath).delete()
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Routing graph build failed (non-fatal): ${e.message}")
            File(routingDbPath).delete()
            return false
        }
    }

    /**
     * Executes an OkHttp [Call] asynchronously, suspending the coroutine
     * instead of blocking a thread. Cancels the HTTP call if the coroutine
     * is cancelled, and closes a response that arrives just as it is.
     */
    private suspend fun executeAsync(call: Call): Response =
        suspendCancellableCoroutine { continuation ->
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onResponse(call: Call, response: Response) {
                    continuation.resume(response) { _, late, _ -> late.close() }
                }
                override fun onFailure(call: Call, e: IOException) {
                    continuation.resumeWithException(e)
                }
            })
        }

    companion object {
        private const val TAG = "TileDownloadService"

        /** Asks the tile HTTP client for a tile only if the device already has it. */
        private val ONLY_IF_CACHED = CacheControl.Builder().onlyIfCached().build()

        /**
         * Minimum time between handing two tiles to the HTTP client, in milliseconds
         * (OSM policy compliance). Retries are spaced by their backoff instead.
         */
        private const val RATE_LIMIT_DELAY_MS = 50L

        /** Number of tiles held in memory before they are written in one database transaction. */
        private const val TILES_PER_BATCH = 150

        /** Maximum number of retry attempts for a failed tile download. */
        private const val MAX_RETRY_ATTEMPTS = 4

        /** Initial backoff delay in milliseconds (doubles each retry). */
        private const val INITIAL_BACKOFF_MS = 2000L
    }
}
