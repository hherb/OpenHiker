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

import android.content.Context
import android.database.sqlite.SQLiteDatabaseCorruptException
import android.database.sqlite.SQLiteFullException
import android.util.Log
import com.openhiker.android.data.db.tiles.TileStore
import com.openhiker.android.data.db.tiles.TileStoreError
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
import dagger.hilt.android.qualifiers.ApplicationContext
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
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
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
import java.util.concurrent.ConcurrentHashMap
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
     * @property failure What went wrong (see [tileFailure]).
     * @property endsDownload Whether the server should not be asked for any other tile either.
     */
    data class Missing(val failure: TileFailure, val endsDownload: Boolean = false) : TileFetch
}

/**
 * Why a tile could not be had.
 *
 * @property cause What went wrong, for the user.
 * @property advice What the user can do about it.
 * @property mayChange Whether a later request for the tile may turn out differently.
 */
internal data class TileFailure(val cause: String, val advice: String, val mayChange: Boolean) {
    /** Cause and advice, to follow "… map tiles could not be downloaded." */
    val text: String get() = "$cause $advice"
}

/**
 * Tells the user why a region could not be completed and what to do about it (#150). Apple
 * has the same texts (`RegionCompleter.problem`).
 *
 * @param error What an attempt threw. The network and the server are never the reason:
 *   [collectTiles] reports those in its result.
 */
internal fun completionProblem(error: Throwable): String {
    val causes = generateSequence(error) { it.cause }
    return when {
        causes.any { it is SQLiteFullException || it.message.orEmpty().contains("ENOSPC") } ->
            "The missing map tiles cannot be added because the storage is full. " +
                "Free some space, and OpenHiker tries again."
        error is TileStoreError.FileNotFound ->
            "The map file of this region is missing. Delete the region and download it again."
        // "no such table": a database without the table of tiles, such as an empty file
        causes.any { it is SQLiteDatabaseCorruptException || it.message.orEmpty().contains("no such table") } ->
            "The map file of this region is damaged. Delete the region and download it again."
        else ->
            "The missing map tiles could not be added. OpenHiker tries again later. (${error.message})"
    }
}

/**
 * How many tiles [collectTiles] stored and how many it had to leave out.
 *
 * @property stored Tiles handed on to be written to the region.
 * @property failed Tiles the device did not have and the server did not deliver.
 * @property pending How many of the failed tiles are worth another try later: all but those
 *   the server refused for good.
 * @property failure Why tiles were left out, or null if none was. If there were several
 *   reasons, the one that ended the download, else the most frequent.
 */
internal data class TileCollection(
    val stored: Int,
    val failed: Int,
    val pending: Int,
    val failure: TileFailure?
) {
    /**
     * Why the pending tiles are missing, for the region list (#162). Null if [failure] does not
     * say: the most frequent reason may be that the server refused others for good, and a
     * completion may have given way to a download.
     */
    val pendingCause: String? get() = failure?.takeIf { it.mayChange && it != INTERRUPTED }?.cause

    /**
     * What the region list shows for [region] after this attempt (#162): its missing-tiles note
     * with [pendingCause] and the new number of pending tiles, or null if there is no cause to
     * name.
     */
    fun noteWithCause(region: RegionMetadata): String? =
        pendingCause?.let { region.copy(pendingTiles = pending).missingTilesNote(it) }
}

/**
 * Why a region was not tried while a pause lasts, for the region list (#166). Another region's
 * server may have asked for it. Apple has the same text (`RegionCompleter.pauseCause`).
 */
internal const val SERVER_PAUSE_CAUSE = "A map server asked for a pause."

/**
 * Runs [collect] and tells [rest] how long the server is to be left alone (#161): for the
 * pause that [gate] still holds, and for the retry time if the server ended the requests.
 * Both also if the fetching was cancelled or failed afterwards, for example because the
 * tiles could not be written (#165).
 *
 * @param rest The memory that outlives the download.
 * @param gate The gate that spaced the requests of [collect].
 * @param collect Fetches the tiles. It calls `onEndedByServer` when the server ends the
 *   requests (see [collectTiles]).
 * @return What [collect] returned.
 */
internal suspend fun leavingServerAlone(
    rest: ServerRest,
    gate: TileServerGate,
    collect: suspend (onEndedByServer: () -> Unit) -> TileCollection
): TileCollection =
    try {
        collect(rest::start)
    } finally {
        // Also after a cancel
        rest.pause(gate.pauseLeftMs)
    }

/**
 * Gathers a region's tiles in two passes and hands them on in batches.
 *
 * Pass 1 takes the tiles the device already has ([localTile]). No request leaves the
 * device, so there is no rate limit. Pass 2 fetches the rest with [fetchTile], several
 * at a time and rate limited (see [mapConcurrently]). A tile that neither pass delivers
 * is left out of the region and counted. When the server wants no more requests
 * ([TileFetch.Missing.endsDownload]), or fails [MAX_GIVEN_UP_IN_A_ROW] tiles in a row,
 * all tiles still to be fetched are left out.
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
 * @param onEndedByServer Called when the fetching ends because the server asked for a pause or
 *   failed tile after tile, before the last batch is written. Not called if the server
 *   answered for no more than half of the tiles given up in a row: then the network may be gone.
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
    onTileStored: (tile: TileCoordinate, stored: Int) -> Unit,
    onEndedByServer: () -> Unit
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
    val failures = mutableMapOf<TileFailure, Int>()
    var finalFailure: TileFailure? = null
    var givenUpInARow = 0
    var unansweredInARow = 0
    var endedByServer = false
    mapConcurrently(missing, maxInFlight, startIntervalMs, fetchTile)
        .takeWhile { (tile, result) ->
            when (result) {
                is TileFetch.Tile -> {
                    givenUpInARow = 0
                    unansweredInARow = 0
                    add(tile, result.data)
                }
                is TileFetch.Missing -> {
                    failures.merge(result.failure, 1, Int::plus)
                    // A refused tile costs one request and says nothing about the others
                    if (result.failure.mayChange) givenUpInARow++
                    if (result.failure == NO_ANSWER) unansweredInARow++
                    if (result.endsDownload) {
                        finalFailure = result.failure
                        endedByServer = result.failure != INTERRUPTED
                    } else if (givenUpInARow >= MAX_GIVEN_UP_IN_A_ROW) {
                        val cause = result.failure.cause
                        Log.w(TAG, "$givenUpInARow tiles in a row given up, not asking for the rest: $cause")
                        finalFailure = result.failure
                        endedByServer = unansweredInARow * 2 < givenUpInARow
                    }
                }
            }
            finalFailure == null
        }
        .collect()
    // Before the write, which may fail (#165)
    if (endedByServer) onEndedByServer()

    // The tiles left over from the final, partial batch
    if (pending.isNotEmpty()) writeBatch(pending)
    return TileCollection(
        stored = stored,
        failed = tiles.size - stored,
        pending = tiles.size - stored - failures.filterKeys { !it.mayChange }.values.sum(),
        failure = finalFailure ?: failures.maxByOrNull { it.value }?.key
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

/**
 * How many tiles in a row may be given up, with none delivered in between, before the
 * server is not asked for any more (#145). Twice the number of tiles fetched at once (18),
 * so the server failed for all of them two times over, which takes about half a minute if
 * it answers at once. Same number as Apple's `TileDownloader.maxGivenUpInARow`.
 */
private const val MAX_GIVEN_UP_IN_A_ROW = 36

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

/** Why a tile is missing whose request got no answer. */
private val NO_ANSWER = TileFailure(
    "The map server could not be reached.",
    "Check the internet connection and try again.",
    mayChange = true
)

/**
 * Ends a completion that gives way to a download the user started, or whose region was
 * deleted. Only logged, see [TileCollection.pendingCause].
 */
internal val INTERRUPTED = TileFailure("Another download started or the region was deleted.", "", mayChange = true)

/**
 * Tells the user why tiles are missing and what to do about it. Same texts as Apple's
 * `TileDownloader.failure`.
 *
 * @param status HTTP status of the last answer, or null if the request got no answer.
 * @param retryAfterMs The wait the server asked for in milliseconds, or null.
 * @return The cause and the advice, one sentence each.
 */
internal fun tileFailure(status: Int?, retryAfterMs: Long?): TileFailure = when {
    status == null -> NO_ANSWER
    asksForPause(status, retryAfterMs) -> {
        // Rounded up, without the overflow that adding to a huge wait would cause
        val minutes = (retryAfterMs ?: 0).let { it / MS_PER_MINUTE + if (it % MS_PER_MINUTE > 0) 1 else 0 }
        val time = if (minutes in 1..MAX_NAMED_WAIT_MINUTES) "in about $minutes min" else "later"
        TileFailure("The map server asked for a pause.", "Try again $time.", mayChange = true)
    }
    status in HTTP_SUCCESS ->
        TileFailure("The map server did not send a map image.", "Try again later.", mayChange = true)
    mayChange(status) ->
        TileFailure("The map server has a problem (HTTP $status).", "Try again later.", mayChange = true)
    else -> TileFailure(
        "The map server does not provide them (HTTP $status).",
        "Choose a lower maximum zoom or another map source.",
        mayChange = false
    )
}

/**
 * Tells the user why tiles are missing after a download, and what happens next: the app
 * fetches the pending ones by itself later; if there are none, the user has to act.
 *
 * @param failure Why tiles are missing.
 * @param failed How many are missing.
 * @param pending How many of them are worth another try.
 */
internal fun missingTilesReason(failure: TileFailure, failed: Int, pending: Int): String {
    if (pending == 0) return failure.text
    val them = if (pending == failed) "them" else "$pending of them"
    return "${failure.cause} OpenHiker keeps trying to get $them in the background."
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
 * the pause then keeps coming back. The gate stays paused as long as the server asked for,
 * but at least [MAX_RETRY_WAIT_MS], so the caller can tell whether to leave the server alone.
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
    // wait; pass the status on from LocalTileInterceptor if that is seen (#151).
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
        if (asksForPause) gate.pause(if (endsDownload) maxOf(pauseMs, MAX_RETRY_WAIT_MS) else pauseMs)
        if (waitMs == null) {
            Log.w(TAG, "Tile $url given up after ${attempt + 1} attempt(s): $failure")
            return TileFetch.Missing(tileFailure(status, serverWaitMs), endsDownload)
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
 * - Failing server: many tiles given up in a row end the fetching too (see [collectTiles])
 * - Batch processing: Writes to the database every [TILES_PER_BATCH] tiles, each
 *   batch in one transaction that never spans a suspension
 * - Retry: up to four attempts, waiting 2s, 4s and 8s between them or as long as
 *   the server asks; a tile the server refuses (403, 404) is asked for once (see
 *   [tileRetryDelayMs])
 * - Missing tiles: a tile that is given up is left out, logged and counted, and the
 *   user is told why; a download that gets no tile at all fails
 * - Completion: a region with missing tiles is kept, and [completeRegions] fetches them
 *   later (started by [RegionCompletionWorker])
 * - Subdomain distribution: Deterministic hash for HTTP cache coherence
 */
@Singleton
class TileDownloadService @Inject constructor(
    @ApplicationContext private val context: Context,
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

    /** Lets only one [completeRegions] run at a time. */
    private val completion = Mutex()

    /**
     * The regions whose last attempt met a problem on this device ([completionProblem]). The
     * user has to solve it, so the note about a pause does not replace it.
     */
    private val regionsWithDeviceProblem: MutableSet<String> = ConcurrentHashMap.newKeySet()

    /**
     * Downloads all tiles for a region and saves them to an MBTiles file.
     *
     * Creates a new MBTiles database at the region's file path, downloads
     * all tiles within the bounding box across the specified zoom levels,
     * and saves the region metadata on completion.
     *
     * Fails before any tile is fetched if the area is too large or crosses 180° longitude, or
     * if the region list cannot be read, and fails if the finished region cannot be added to
     * the list. The region's files are removed then, and when the download is cancelled. A
     * cancel that arrives while the finished region is being added to the list comes too late:
     * the region is kept (see [listFinishedRegion]).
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
            TileRange.downloadProblem(boundingBox, minZoom..maxZoom)?.let { throw IOException(it) }
            // Fail before any tile is fetched if the region list cannot be read: save()
            // would refuse to add the finished region
            regionRepository.loadAll()
            regionRepository.loadError.value?.let { throw IOException(it) }

            store.create(name, boundingBox, minZoom, maxZoom, tileServer.id)

            val region = RegionMetadata(
                id = regionId,
                name = name,
                boundingBox = boundingBox,
                minZoom = minZoom,
                maxZoom = maxZoom,
                tileCount = 0
            )
            val allTiles = region.allTiles()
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
            val (downloadedCount, failedCount, pendingCount, failure) = collectRegionTiles(
                tiles = allTiles,
                tileServer = tileServer,
                gate = gate,
                store = store,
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
                Log.w(TAG, "Region $regionId: $failedCount of $totalTiles tiles could not be downloaded. ${failure?.text}")
            }
            if (downloadedCount == 0) {
                throw IOException("None of the $totalTiles map tiles could be downloaded. ${failure?.text}")
            }

            // Build routing graph (OSM trail data + elevation + routing database)
            val routingDataBuilt = buildRoutingGraph(
                regionId = regionId,
                boundingBox = boundingBox,
                totalTiles = totalTiles,
                downloadedTiles = downloadedCount
            )

            // Save region metadata
            val metadata = region.copy(
                tileCount = downloadedCount,
                hasRoutingData = routingDataBuilt,
                pendingTiles = pendingCount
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
                        missingTilesReason = failure?.let { missingTilesReason(it, failedCount, pendingCount) }
                    )
                }
            )
            // Not at once: the server or the network just gave a reason to stop
            if (pendingCount > 0) RegionCompletionWorker.schedule(context, RegionCompletionWorker.RETRY_MINUTES)

            regionId
        } catch (e: CancellationException) {
            // Cancelled before the region was listed (listFinishedRegion cannot be
            // cancelled): nothing lists the partial files, so remove them
            removePartialFiles(store, regionId)
            _progress.value = null
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "Region download $regionId failed", e)
            // Remove the partial files, as on cancellation: nothing lists them
            removePartialFiles(store, regionId)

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
            notePause()
        }
    }

    /**
     * Removes the files of a download that nothing lists. A failure is logged: such a file only
     * takes up space.
     *
     * @param store The download's tile file.
     * @param regionId The id the region would have had.
     */
    private fun removePartialFiles(store: WritableTileStore, regionId: String) {
        runCatching { store.close() }.onFailure { Log.w(TAG, "Region $regionId: cannot close its tile file", it) }
        for (path in listOf(regionRepository.mbtilesPath(regionId), regionRepository.routingDbPath(regionId))) {
            val file = File(path)
            if (file.exists() && !file.delete()) Log.w(TAG, "Cannot delete the unfinished region file $path")
        }
    }

    /**
     * Says in the region list that a server's pause keeps the incomplete regions from being
     * completed (#166), if one lasts. Without this the list would go on naming the reason of a
     * region's own last attempt.
     */
    private fun notePause() {
        if (!RegionCompletionWorker.serverRest.isPaused) return
        regionRepository.regions.value.filter { it.pendingTiles != 0 }.forEach(::notePause)
    }

    /** Says in the region list that a pause keeps [region] from being completed. */
    private fun notePause(region: RegionMetadata) {
        if (region.id in regionsWithDeviceProblem) return
        region.missingTilesNote(SERVER_PAUSE_CAUSE)?.let { regionRepository.reportCompletionProblem(region.id, it) }
    }

    /** Shows [error], a problem on this device, in the region list until the next attempt. */
    private fun reportDeviceProblem(regionId: String, error: Throwable) {
        regionsWithDeviceProblem += regionId
        regionRepository.reportCompletionProblem(regionId, completionProblem(error))
    }

    /**
     * Fetches [tiles] into an open region file, as [collectTiles] describes. Afterwards
     * [RegionCompletionWorker.serverRest] knows how long the server is to be left alone (see
     * [leavingServerAlone]).
     *
     * @param tiles The tiles to fetch.
     * @param tileServer The tile server to fetch them from.
     * @param gate Spaces the requests.
     * @param store The region's file. The batches are written from the calling coroutine.
     * @param mayAsk Whether the server may be asked for tiles now. Once false, no more
     *   tiles are fetched.
     * @param onTileStored See [collectTiles].
     */
    private suspend fun collectRegionTiles(
        tiles: List<TileCoordinate>,
        tileServer: TileServer,
        gate: TileServerGate,
        store: WritableTileStore,
        mayAsk: () -> Boolean = { true },
        onTileStored: (tile: TileCoordinate, stored: Int) -> Unit = { _, _ -> }
    ): TileCollection = leavingServerAlone(RegionCompletionWorker.serverRest, gate) { onEndedByServer ->
        collectTiles(
            tiles = tiles,
            localTile = { tile -> localTile(tile, tileServer) },
            fetchTile = { tile ->
                if (mayAsk()) {
                    fetchTileWithRetry(httpClient, tileServer.buildTileUrl(tile.x, tile.y, tile.z), gate)
                } else {
                    TileFetch.Missing(INTERRUPTED, endsDownload = true)
                }
            },
            maxInFlight = httpClient.dispatcher.maxRequests,
            startIntervalMs = RATE_LIMIT_DELAY_MS,
            batchSize = TILES_PER_BATCH,
            writeBatch = store::insertTiles,
            onTileStored = onTileStored,
            onEndedByServer = onEndedByServer
        )
    }

    /**
     * Fetches the tiles that are missing from the downloaded regions.
     *
     * Every batch of tiles that arrives is kept, even if the attempt ends early. Gives way to
     * a download the user started, and asks the server for nothing while a pause lasts that it
     * asked for since the app's process started (up to [ServerRest.MAX_PAUSE_HOURS] hours). The
     * region list then says why a region was not tried (#166).
     *
     * @return True if no region is left with tiles worth another try.
     * @throws IOException If the region list cannot be read.
     */
    suspend fun completeRegions(): Boolean = completion.withLock {
        withContext(Dispatchers.IO) {
            regionRepository.loadAll()
            regionRepository.loadError.value?.let { throw IOException(it) }
            regionRepository.regions.value
                // Without a number the region is from an older version, which may have counted
                // tiles it did not get, so its file is checked once
                .filter { it.pendingTiles != 0 }
                // A region that stays incomplete must not keep the ones after it waiting
                .map { region ->
                    if (RegionCompletionWorker.serverRest.isPaused) {
                        notePause(region)
                        false
                    } else {
                        !_isDownloading.value && completeRegion(region)
                    }
                }
                .all { it }
                .also { done ->
                    if (!done && RegionCompletionWorker.serverRest.isPaused) {
                        Log.i(TAG, "A map server asked for a pause: the incomplete regions wait until it is over")
                    }
                }
        }
    }

    /**
     * Fetches the missing tiles of one region and records the new counts.
     *
     * They are added to a copy, which then replaces the region's file. The map may have that
     * file open, and MapLibre reads it with an SQLite of its own: a write to the file by
     * Android's SQLite could make such a read fail and end the app.
     *
     * A problem on the device, or why the server or the network left tiles pending (#162), is
     * reported to the repository, which the region list shows.
     *
     * @return True if no tile is left that is worth another try. Also true if the region's
     *   file is gone or its tile server is unknown, because trying again cannot help then.
     */
    private suspend fun completeRegion(region: RegionMetadata): Boolean {
        val path = regionRepository.mbtilesPath(region.id)
        if (!File(path).exists()) {
            Log.w(TAG, "Region ${region.id} cannot be completed: its file is missing")
            reportDeviceProblem(region.id, TileStoreError.FileNotFound(path))
            return true
        }
        return try {
            val (serverId, storedTiles) = TileStore(path).use { store ->
                store.open()
                // Not a guessed server: its tiles would stay in a map of another style for good
                store.metadata?.recordedTileServerId to store.storedTiles()
            }
            val tileServer = TileServer.ALL.firstOrNull { it.id == serverId }
            if (tileServer == null) {
                Log.w(TAG, "Region ${region.id} cannot be completed: unknown tile server $serverId")
                // So the region list does not promise to keep trying
                regionRepository.updateTiles(region.id, storedTiles.size, pendingTiles = 0)
                return true
            }
            // In random order: a block of tiles the server always fails for ends the attempt
            // early, and must not keep the tiles after it from ever being asked for
            val missingTiles = (region.allTiles() - storedTiles).shuffled()
            if (missingTiles.isEmpty()) {
                regionRepository.updateTiles(region.id, storedTiles.size, pendingTiles = 0)
                return true
            }

            // Left behind if the app was killed during an earlier attempt. SQLite would play the
            // journal of that copy back into the new one.
            completionDirectory.deleteRecursively()
            val copy = File(path).copyTo(File(completionDirectory, File(path).name))
            val result = try {
                WritableTileStore(copy.path).use { store ->
                    store.openExisting()
                    collectRegionTiles(
                        tiles = missingTiles,
                        tileServer = tileServer,
                        gate = TileServerGate(RATE_LIMIT_DELAY_MS),
                        store = store,
                        mayAsk = {
                            !_isDownloading.value && regionRepository.regions.value.any { it.id == region.id }
                        }
                    )
                }
            } catch (e: CancellationException) {
                keepTilesOfCancelledAttempt(region.id, copy, storedTiles.size, missingTiles.size)
                throw e
            }
            regionRepository.updateTiles(
                region.id, storedTiles.size + result.stored, result.pending, copy.takeIf { result.stored > 0 },
                problem = result.noteWithCause(region)
            )
            regionsWithDeviceProblem -= region.id
            Log.i(TAG, "Region ${region.id}: ${result.stored} missing tiles added, ${result.pending} to go. " +
                result.failure?.cause.orEmpty())
            result.pending == 0
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Region ${region.id} could not be completed, trying again later", e)
            reportDeviceProblem(region.id, e)
            false
        } finally {
            completionDirectory.deleteRecursively()
        }
    }

    /**
     * Puts the tiles that an attempt got before it was cancelled into the region. A failure
     * is logged; the next attempt then has to get them again.
     *
     * @param regionId The region.
     * @param copy The copy of the region's file that the attempt added tiles to.
     * @param storedBefore How many tiles the region had before the attempt.
     * @param missingBefore How many it lacked.
     */
    private suspend fun keepTilesOfCancelledAttempt(
        regionId: String,
        copy: File,
        storedBefore: Int,
        missingBefore: Int
    ) = withContext(NonCancellable) {
        try {
            val stored = TileStore(copy.path).use { store ->
                store.open()
                store.storedTiles().size
            }
            if (stored > storedBefore) {
                regionRepository.updateTiles(regionId, stored, storedBefore + missingBefore - stored, copy)
            }
        } catch (e: Exception) {
            Log.w(TAG, "Region $regionId: the tiles of a cancelled attempt are lost", e)
        }
    }

    /** The folder for the copy of the region that is being completed. */
    private val completionDirectory: File get() = File(context.cacheDir, COMPLETION_DIR)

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
        /** Name of the cache folder that [completionDirectory]. */
        private const val COMPLETION_DIR = "region_completion"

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
