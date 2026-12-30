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
import com.openhiker.android.di.isTileImage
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
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.takeWhile
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.CacheControl
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Headers
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.File
import java.io.IOException
import kotlin.coroutines.resumeWithException
import java.util.UUID
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton

/** What became of one tile that was asked for from the server. */
internal sealed interface TileFetch {
    /** The tile arrived; [data] is its image data. */
    class Tile(val data: ByteArray) : TileFetch

    /**
     * The tile was given up.
     *
     * @property reason What went wrong and what to do, for the user (see [tileFailureReason]).
     * @property endsDownload Whether the server should not be asked for any other tile either.
     */
    data class Missing(val reason: String, val endsDownload: Boolean = false) : TileFetch
}

/**
 * How many tiles [collectTiles] stored and how many it had to leave out.
 *
 * @property stored Tiles handed on to be written to the region.
 * @property failed Tiles the device did not have and the server did not deliver.
 * @property failureReason Why tiles were left out, for the user, or null if none was. If
 *   there were several reasons, the one that ended the download, else the most frequent.
 */
internal data class TileCollection(val stored: Int, val failed: Int, val failureReason: String?)

/**
 * Gathers a region's tiles in two passes and hands them on in batches.
 *
 * Pass 1 takes the tiles the device already has ([localTile]). No request leaves the
 * device, so there is no rate limit. Pass 2 fetches the rest with [fetchTile], several
 * at a time and rate limited (see [mapConcurrently]). A tile that neither pass delivers
 * is left out of the region and counted. When the server wants no more requests
 * ([TileFetch.Missing.endsDownload]), all tiles still to be fetched are left out.
 *
 * @param tiles Every tile of the region.
 * @param localTile Returns a tile without using the network, or null if the device
 *   does not have it.
 * @param fetchTile Fetches a tile from the server, or tells why it cannot be had.
 * @param maxInFlight Maximum number of [fetchTile] calls running at the same time.
 * @param startIntervalMs Minimum time in milliseconds between two [fetchTile] starts.
 * @param batchSize Number of tiles handed to [writeBatch] at a time; the last batch
 *   may be smaller.
 * @param writeBatch Stores one batch. The list is reused once the call returns, so it
 *   must not be kept. Only ever called from the collecting coroutine.
 * @param onTileStored Called for each tile taken, with the tile and the number of
 *   tiles taken so far.
 * @return The number of tiles stored, the number left out, and why.
 */
internal suspend fun collectTiles(
    tiles: List<TileCoordinate>,
    localTile: suspend (TileCoordinate) -> ByteArray?,
    fetchTile: suspend (TileCoordinate) -> TileFetch,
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
    val reasons = mutableMapOf<String, Int>()
    var finalReason: String? = null
    mapConcurrently(missing, maxInFlight, startIntervalMs, fetchTile)
        .takeWhile { (tile, result) ->
            when (result) {
                is TileFetch.Tile -> add(tile, result.data)
                is TileFetch.Missing -> {
                    reasons.merge(result.reason, 1, Int::plus)
                    if (result.endsDownload) finalReason = result.reason
                }
            }
            finalReason == null
        }
        .collect()

    // The tiles left over from the final, partial batch
    if (pending.isNotEmpty()) writeBatch(pending)
    return TileCollection(
        stored = stored,
        failed = tiles.size - stored,
        failureReason = finalReason ?: reasons.maxByOrNull { it.value }?.key
    )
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

private const val TAG = "TileDownloadService"

/**
 * How many attempts a tile gets before it is given up, the first included. OkHttp may
 * itself resend a 408, or a 503 with `Retry-After: 0`, once within an attempt.
 */
private const val MAX_TILE_ATTEMPTS = 4

/** Wait after a tile's first failed attempt, in milliseconds. Doubles with each further attempt. */
private const val INITIAL_BACKOFF_MS = 2000L

/**
 * Longest wait before a tile's next attempt, in milliseconds. A tile that needs a longer
 * one is given up.
 */
private const val MAX_RETRY_WAIT_MS = 60_000L

/** HTTP 408 Request Timeout: the server gave up waiting for the request; it may be sent again. */
private const val HTTP_REQUEST_TIMEOUT = 408

/** HTTP 429 Too Many Requests: the server asks the client to slow down. */
private const val HTTP_TOO_MANY_REQUESTS = 429

/** First HTTP status of the server-error range (5xx). */
private const val HTTP_SERVER_ERROR_MIN = 500

/** The HTTP statuses of a successful answer (2xx). */
private val HTTP_SUCCESS = 200..299

/** Milliseconds in a minute, to tell the user when to try again. */
private const val MS_PER_MINUTE = 60_000L

/** Longest wait, in minutes, that is named to the user (a day). A longer one is just "later". */
private const val MAX_NAMED_WAIT_MINUTES = 24 * 60L

/**
 * Whether a tile request that failed may turn out differently next time.
 *
 * True for a request that got no answer (a network error), a 2xx answer without a tile
 * image (see [isTileImage]), 408, 429 and every 5xx. Any other status is the server's
 * final word, for example 404 for a zoom level it does not offer or 403 for a request it
 * does not allow. Asking again would only add load (#122).
 *
 * @param status HTTP status of the answer, or null if the request got no answer.
 */
private fun mayChange(status: Int?): Boolean =
    status == null || status in HTTP_SUCCESS || status == HTTP_REQUEST_TIMEOUT ||
        status == HTTP_TOO_MANY_REQUESTS || status >= HTTP_SERVER_ERROR_MIN

/**
 * Whether the server asks for fewer requests: it answered 429, or it named a wait in
 * `Retry-After`. That concerns the whole download, not just the tile (#137).
 *
 * @param status HTTP status of the answer, or null if the request got no answer.
 * @param retryAfterMs The wait the server asked for in milliseconds, or null.
 */
private fun asksForPause(status: Int?, retryAfterMs: Long?): Boolean =
    status == HTTP_TOO_MANY_REQUESTS || (retryAfterMs != null && mayChange(status))

/**
 * Tells the user why tiles are missing and what to do about it. Same texts as Apple's
 * `TileDownloader.failureReason`.
 *
 * @param status HTTP status of the last answer, or null if the request got no answer.
 * @param retryAfterMs The wait the server asked for in milliseconds, or null.
 * @return One or two sentences that follow "… map tiles could not be downloaded."
 */
internal fun tileFailureReason(status: Int?, retryAfterMs: Long?): String = when {
    status == null ->
        "The map server could not be reached. Check the internet connection and try again."
    asksForPause(status, retryAfterMs) -> {
        // Rounded up, without the overflow that adding to a huge wait would cause
        val minutes = (retryAfterMs ?: 0).let { it / MS_PER_MINUTE + if (it % MS_PER_MINUTE > 0) 1 else 0 }
        val time = if (minutes in 1..MAX_NAMED_WAIT_MINUTES) "in about $minutes min" else "later"
        "The map server asked for a pause. Try again $time."
    }
    status in HTTP_SUCCESS -> "The map server did not send a map image. Try again later."
    mayChange(status) -> "The map server has a problem (HTTP $status). Try again later."
    else -> "The map server does not provide them (HTTP $status). Choose a lower maximum zoom " +
        "or another map source."
}

/**
 * Decides whether a tile request that failed is tried again, and after how long.
 *
 * Only a request that may turn out differently is tried again (see [mayChange]).
 *
 * The wait doubles with each attempt, starting at [INITIAL_BACKOFF_MS]. A longer wait
 * that the server asked for in `Retry-After` replaces it. A tile that would have to
 * wait longer than [MAX_RETRY_WAIT_MS] is given up, because it would hold one of the
 * download's request slots for all that time.
 *
 * @param attempt Zero-based number of the attempt that just failed.
 * @param status HTTP status of the answer, or null if the request got no answer.
 * @param retryAfterMs The wait the server asked for in milliseconds (see
 *   [retryAfterMs]), or null if it named none.
 * @return Milliseconds to wait before the next attempt, or null to give the tile up.
 */
internal fun tileRetryDelayMs(attempt: Int, status: Int?, retryAfterMs: Long?): Long? {
    if (attempt >= MAX_TILE_ATTEMPTS - 1 || !mayChange(status)) return null
    val waitMs = maxOf(INITIAL_BACKOFF_MS shl attempt, retryAfterMs ?: 0L)
    return waitMs.takeIf { it <= MAX_RETRY_WAIT_MS }
}

/**
 * Reads how long the server asks the client to wait from the `Retry-After` header.
 *
 * The header holds either a number of seconds or an HTTP date.
 *
 * @param headers The headers of the server's answer.
 * @param nowMs The current time in milliseconds since the epoch, for the date form.
 * @return The wait in milliseconds, never negative, or null if the header is missing
 *   or cannot be read.
 */
internal fun retryAfterMs(headers: Headers, nowMs: Long): Long? {
    val seconds = headers["Retry-After"]?.toLongOrNull()
    // TimeUnit saturates at Long.MAX_VALUE where a multiplication would overflow
    val waitMs = seconds?.let(TimeUnit.SECONDS::toMillis)
        ?: headers.getDate("Retry-After")?.let { it.time - nowMs }
    return waitMs?.coerceAtLeast(0)
}

/**
 * Fetches one tile from the server, trying again as [tileRetryDelayMs] allows.
 *
 * A successful answer that is empty or no image ([isTileImage], #142) counts as a
 * failure. Every failure is logged, the one that gives the tile up as a warning; the
 * caller counts the tile as missing and tells the user.
 *
 * A wait the server asks for ([asksForPause]) holds back the other tiles too. Such an
 * answer ends the whole download if the wait is longer than [MAX_RETRY_WAIT_MS], or if it
 * was this tile's last attempt and the server delivered no other tile since its first:
 * the pause then keeps coming back.
 *
 * If the request fails for any reason but the tile HTTP client still has an expired
 * copy of the tile, the client answers with that copy and it is returned: an old tile
 * is better in an offline region than a hole.
 *
 * @param client The HTTP client to send the requests with.
 * @param url The tile's URL.
 * @param gate Spaces the requests of the download that the tile belongs to.
 * @return The tile, or why it was given up.
 */
internal suspend fun fetchTileWithRetry(
    client: OkHttpClient,
    url: String,
    gate: TileServerGate
): TileFetch {
    // shortcut: a tile whose expired copy the client answers with hides the server's
    // wait; pass the status on from LocalTileInterceptor if that is seen.
    val deliveredBefore = gate.tilesDelivered
    var attempt = 0
    while (true) {
        gate.awaitTurn()
        var status: Int? = null
        var serverWaitMs: Long? = null
        val failure = try {
            executeAsync(client.newCall(Request.Builder().url(url).build())).use { response ->
                val data = if (response.isSuccessful) response.body?.bytes() else null
                val contentType = response.header("Content-Type")
                if (data != null && isTileImage(contentType, data)) {
                    gate.tileArrived()
                    return TileFetch.Tile(data)
                }
                status = response.code
                serverWaitMs = retryAfterMs(response.headers, System.currentTimeMillis())
                val asked = serverWaitMs?.let { ", server asks for a wait of $it ms" }.orEmpty()
                val size = "${data?.size ?: 0} bytes of ${contentType ?: "no content type"}"
                "HTTP ${response.code}" + (if (response.isSuccessful) ", $size" else "") + asked
            }
        } catch (e: IOException) {
            e.toString()
        }

        val waitMs = tileRetryDelayMs(attempt, status, serverWaitMs)
        val asksForPause = asksForPause(status, serverWaitMs)
        val pauseMs = waitMs ?: serverWaitMs ?: 0
        val endsDownload = asksForPause && (
            pauseMs > MAX_RETRY_WAIT_MS ||
                (waitMs == null && gate.tilesDelivered == deliveredBefore)
            )
        if (asksForPause && !endsDownload) gate.pause(pauseMs)
        if (waitMs == null) {
            Log.w(TAG, "Tile $url given up after ${attempt + 1} attempt(s): $failure")
            return TileFetch.Missing(tileFailureReason(status, serverWaitMs), endsDownload)
        }
        Log.d(TAG, "Tile $url: $failure; trying again in $waitMs ms")
        if (!asksForPause) delay(waitMs)
        attempt++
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
 * - Rate limiting: a request, retries included, is handed to the HTTP client at most
 *   every 50ms to respect OSM policy (see [TileServerGate])
 * - Server pauses: when the server asks for a wait, all tiles wait; one of more than a
 *   minute, or one that keeps coming back, ends the fetching (see [fetchTileWithRetry])
 * - Batch processing: Writes to the database every [TILES_PER_BATCH] tiles, each
 *   batch in one transaction that never spans a suspension
 * - Retry: up to four attempts, waiting 2s, 4s and 8s between them or as long as
 *   the server asks; a tile the server refuses (403, 404) is asked for once (see
 *   [tileRetryDelayMs])
 * - Missing tiles: a tile that is given up is left out, logged and counted, and the
 *   user is told why; a download that gets no tile at all fails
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

            val gate = TileServerGate(
                startIntervalMs = RATE_LIMIT_DELAY_MS,
                onPause = { _progress.update { it?.copy(status = DownloadStatus.WAITING_FOR_SERVER) } }
            )
            // Batches are written and stored tiles are reported from this coroutine only,
            // so the store has a single writer.
            val (downloadedCount, failedCount, failureReason) = collectTiles(
                tiles = allTiles,
                localTile = { tile -> localTile(tile, tileServer) },
                fetchTile = { tile ->
                    fetchTileWithRetry(httpClient, tileServer.buildTileUrl(tile.x, tile.y, tile.z), gate)
                },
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
                        // Tiles asked for before a pause still arrive during it
                        status = if (gate.isPaused) {
                            DownloadStatus.WAITING_FOR_SERVER
                        } else {
                            DownloadStatus.DOWNLOADING
                        }
                    )
                }
            )

            store.close()

            if (failedCount > 0) {
                Log.w(TAG, "Region $regionId: $failedCount of $totalTiles tiles could not be downloaded. $failureReason")
            }
            if (downloadedCount == 0) {
                throw IOException("None of the $totalTiles map tiles could be downloaded. $failureReason")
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
                        status = DownloadStatus.COMPLETED,
                        missingTilesReason = failureReason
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
     * [fetchTileWithRetry]).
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

    companion object {
        /** Asks the tile HTTP client for a tile only if the device already has it. */
        private val ONLY_IF_CACHED = CacheControl.Builder().onlyIfCached().build()

        /**
         * Minimum time between handing two requests to the HTTP client, in milliseconds
         * (OSM policy compliance).
         */
        private const val RATE_LIMIT_DELAY_MS = 50L

        /** Number of tiles held in memory before they are written in one database transaction. */
        private const val TILES_PER_BATCH = 150
    }
}
