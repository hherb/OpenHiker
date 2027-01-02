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

import com.openhiker.android.di.buildTileClient
import com.openhiker.core.model.TileServer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import okhttp3.Headers.Companion.headersOf
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.concurrent.TimeUnit

/**
 * Tests the retry policy of a region download's tile requests (#122): which failures
 * are tried again ([tileRetryDelayMs]), how `Retry-After` is read ([retryAfterMs]),
 * and both together against a local web server ([fetchTileWithRetry]).
 *
 * The waits run on the test's virtual clock, so `currentTime` is the total time a
 * real download would have waited.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class TileRetryTest {

    @get:Rule
    val server = MockWebServer()

    @get:Rule
    val cacheDir = TemporaryFolder()

    private val client = OkHttpClient()

    /** The client the app downloads with, disk cache and interceptors included. */
    private fun appClient(): OkHttpClient = buildTileClient(
        cacheDir = cacheDir.root,
        maxRequests = 18,
        maxRequestsPerHost = 6,
        localTile = { _, _ -> null },
        servers = listOf(
            TileServer(
                id = "t",
                displayName = "Test",
                urlTemplate = server.url("/").toString() + "{z}/{x}/{y}.png",
                subdomains = emptyList(),
                attribution = ""
            )
        )
    )

    /** A tile with [body] as its image data. */
    private fun tile(body: String): MockResponse =
        MockResponse().setHeader("Content-Type", "image/png").setBody(body)

    /** A response with [code] and no body. */
    private fun status(code: Int): MockResponse = MockResponse().setResponseCode(code)

    /** A gate on the test's virtual clock that reports each pause to [onPause]. */
    private fun TestScope.gate(onPause: () -> Unit = {}) =
        TileServerGate(startIntervalMs = 50, nowMs = { currentTime }, onPause = onPause)

    /** Queues [responses] and asks the local server for a tile through [gate]. */
    private suspend fun TestScope.ask(
        vararg responses: MockResponse,
        with: OkHttpClient = client,
        gate: TileServerGate = gate()
    ): TileFetch {
        responses.forEach(server::enqueue)
        return fetchTileWithRetry(with, server.url("/8/1/2.png").toString(), gate)
    }

    /** Like [ask], but returns the tile's data as text, or null if the tile was given up. */
    private suspend fun TestScope.fetch(
        vararg responses: MockResponse,
        with: OkHttpClient = client
    ): String? = (ask(*responses, with = with) as? TileFetch.Tile)?.data?.decodeToString()

    // --- tileRetryDelayMs ---

    @Test
    fun `the wait doubles with each attempt`() {
        assertEquals(listOf(2_000L, 4_000L, 8_000L), (0..2).map { tileRetryDelayMs(it, 503, null) })
    }

    @Test
    fun `the fourth failure is the last`() {
        assertNull(tileRetryDelayMs(attempt = 3, status = 503, retryAfterMs = null))
    }

    @Test
    fun `no answer, an empty tile, 408, 429 and server errors are tried again`() {
        listOf(null, 200, 204, 408, 429, 500, 502, 503, 504).forEach { status ->
            assertEquals("status $status", 2_000L, tileRetryDelayMs(0, status, null))
        }
    }

    @Test
    fun `an answer that will not change is not asked for again`() {
        listOf(301, 304, 400, 401, 403, 404, 410, 418).forEach { status ->
            assertNull("status $status", tileRetryDelayMs(0, status, null))
        }
    }

    @Test
    fun `a longer wait asked for by the server replaces the backoff`() {
        assertEquals(5_000L, tileRetryDelayMs(0, 429, retryAfterMs = 5_000))
        assertEquals(60_000L, tileRetryDelayMs(0, 503, retryAfterMs = 60_000))
    }

    @Test
    fun `a shorter wait asked for by the server does not shorten the backoff`() {
        assertEquals(4_000L, tileRetryDelayMs(1, 429, retryAfterMs = 1_000))
    }

    @Test
    fun `a wait of more than a minute gives the tile up`() {
        assertNull(tileRetryDelayMs(0, 429, retryAfterMs = 60_001))
        assertNull(tileRetryDelayMs(0, 503, retryAfterMs = Long.MAX_VALUE))
    }

    @Test
    fun `Retry-After does not bring back an answer that will not change`() {
        assertNull(tileRetryDelayMs(0, 403, retryAfterMs = 1_000))
    }

    // --- retryAfterMs ---

    @Test
    fun `Retry-After in seconds is read`() {
        assertEquals(120_000L, retryAfterMs(headersOf("Retry-After", "120"), nowMs = 0))
    }

    @Test
    fun `Retry-After as a date is the time left until then`() {
        val headers = headersOf("Retry-After", "Thu, 01 Jan 1970 00:01:30 GMT")
        assertEquals(60_000L, retryAfterMs(headers, nowMs = 30_000))
    }

    @Test
    fun `a Retry-After in the past is no wait`() {
        val past = headersOf("Retry-After", "Thu, 01 Jan 1970 00:00:10 GMT")
        assertEquals(0L, retryAfterMs(past, nowMs = 30_000))
        assertEquals(0L, retryAfterMs(headersOf("Retry-After", "-5"), nowMs = 0))
    }

    @Test
    fun `a huge Retry-After does not overflow`() {
        val huge = headersOf("Retry-After", "${Long.MAX_VALUE}")
        assertEquals(Long.MAX_VALUE, retryAfterMs(huge, nowMs = 0))
    }

    @Test
    fun `a missing or unreadable Retry-After is null`() {
        assertNull(retryAfterMs(headersOf(), nowMs = 0))
        assertNull(retryAfterMs(headersOf("Retry-After", "soon"), nowMs = 0))
    }

    // --- fetchTileWithRetry ---

    @Test
    fun `a tile is returned without a wait`() = runTest {
        assertEquals("tile", fetch(tile("tile")))
        assertEquals(0L, currentTime)
    }

    @Test
    fun `a missing tile is asked for once`() = runTest {
        assertNull(fetch(status(404), tile("never asked for")))
        assertEquals(1, server.requestCount)
        assertEquals(0L, currentTime)
    }

    @Test
    fun `a forbidden tile is asked for once`() = runTest {
        assertNull(fetch(status(403), tile("never asked for")))
        assertEquals(1, server.requestCount)
    }

    @Test
    fun `server errors are retried with a doubling wait`() = runTest {
        assertEquals("tile", fetch(status(503), status(500), tile("tile")))
        assertEquals(3, server.requestCount)
        assertEquals(6_000L, currentTime)
    }

    @Test
    fun `a tile that fails four times is given up`() = runTest {
        val late = tile("late")
        assertNull(fetch(status(500), status(500), status(500), status(500), late))
        assertEquals(4, server.requestCount)
        assertEquals(14_000L, currentTime)
    }

    @Test
    fun `an empty tile is retried`() = runTest {
        assertEquals("tile", fetch(MockResponse(), tile("tile")))
        assertEquals(2_000L, currentTime)
    }

    @Test
    fun `a page sent with status 200 is not a tile`() = runTest {
        val page = MockResponse().setHeader("Content-Type", "text/html").setBody("<html>error</html>")
        assertNull(fetch(page, page, page, page, tile("late")))
        assertEquals(4, server.requestCount)
        assertEquals(14_000L, currentTime)
    }

    @Test
    fun `a dropped connection is retried`() = runTest {
        val dropped = MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AT_START)
        assertEquals("tile", fetch(dropped, tile("tile")))
        assertEquals(2_000L, currentTime)
    }

    @Test
    fun `the server's Retry-After is waited out`() = runTest {
        val busy = status(429).setHeader("Retry-After", "5")
        assertEquals("tile", fetch(busy, tile("tile")))
        assertEquals(5_000L, currentTime)
    }

    @Test
    fun `a server that asks for a long pause is not asked again`() = runTest {
        val busy = status(429).setHeader("Retry-After", "3600")
        assertNull(fetch(busy, tile("never asked for")))
        assertEquals(1, server.requestCount)
        assertEquals(0L, currentTime)
    }

    @Test
    fun `a Retry-After date is compared with the current time`() = runTest {
        val past = status(429).setHeader("Retry-After", "Sat, 01 Jan 2000 00:00:00 GMT")
        assertEquals("tile", fetch(past, tile("tile")))
        assertEquals(2_000L, currentTime)
    }

    @Test
    fun `a Retry-After counts only for the attempt it came with`() = runTest {
        val busy = status(429).setHeader("Retry-After", "5")
        assertEquals("tile", fetch(busy, status(500), tile("tile")))
        assertEquals(5_000L + 4_000L, currentTime)
    }

    @Test
    fun `the app's client asks the server again after an empty tile`() = runTest {
        assertEquals("tile", fetch(MockResponse(), tile("tile"), with = appClient()))
        assertEquals(2, server.requestCount)
        assertEquals(2_000L, currentTime)
    }

    @Test
    fun `the app's client passes on the server's Retry-After`() = runTest {
        val busy = status(429).setHeader("Retry-After", "5")
        assertEquals("tile", fetch(busy, tile("tile"), with = appClient()))
        assertEquals(5_000L, currentTime)
    }

    // --- the pause all tiles share (#137) ---

    @Test
    fun `a tile is not asked for while the server's pause lasts`() = runTest {
        val gate = gate()
        gate.pause(30_000)
        assertTrue(ask(tile("tile"), gate = gate) is TileFetch.Tile)
        assertEquals(30_000L, currentTime)
    }

    @Test
    fun `a server that asks for a wait pauses every tile`() = runTest {
        var pausedAt: Long? = null
        val gate = gate(onPause = { pausedAt = currentTime })
        ask(status(429).setHeader("Retry-After", "20"), tile("tile"), gate = gate)
        assertEquals(0L, pausedAt)
        assertEquals(20_000L, currentTime)
    }

    @Test
    fun `a server error without Retry-After holds up only its own tile`() = runTest {
        var pauses = 0
        ask(status(503), tile("tile"), gate = gate(onPause = { pauses++ }))
        assertEquals(0, pauses)
    }

    @Test
    fun `the last attempt's Retry-After still pauses the other tiles`() = runTest {
        lateinit var gate: TileServerGate
        gate = gate(onPause = { gate.tileArrived() })
        val brief = status(503).setHeader("Retry-After", "1")
        val busy = status(503).setHeader("Retry-After", "30")
        ask(brief, status(500), status(500), busy, gate = gate)
        assertTrue(gate.isPaused)
        assertEquals(14_000L, currentTime)
    }

    @Test
    fun `a pause of more than a minute ends the download`() = runTest {
        val gate = gate()
        val result = ask(status(429).setHeader("Retry-After", "3600"), gate = gate)
        assertEquals(TileFetch.Missing(tileFailure(429, 3_600_000), endsDownload = true), result)
        assertTrue("the next attempt must wait too", gate.isPaused)
        assertEquals(3_600_000L, gate.pauseLeftMs)
        assertEquals(1, server.requestCount)
    }

    @Test
    fun `a pause without a time still leaves the server alone`() = runTest {
        val gate = gate()
        val busy = status(429)
        assertTrue((ask(busy, busy, busy, busy, gate = gate) as TileFetch.Missing).endsDownload)
        assertEquals(60_000L, gate.pauseLeftMs)
    }

    @Test
    fun `a pause that keeps coming back ends the download`() = runTest {
        val busy = status(429).setHeader("Retry-After", "60")
        val result = ask(busy, busy, busy, busy) as TileFetch.Missing
        assertTrue(result.endsDownload)
        assertEquals(180_000L, currentTime)
    }

    @Test
    fun `a busy server that delivers other tiles does not end the download`() = runTest {
        lateinit var gate: TileServerGate
        gate = gate(onPause = { gate.tileArrived() })
        val result = ask(status(429), status(429), status(429), status(429), gate = gate)
        assertEquals(
            TileFetch.Missing(tileFailure(429, null), endsDownload = false),
            result
        )
    }

    @Test
    fun `a refused tile does not end the download`() = runTest {
        assertEquals(false, (ask(status(404)) as TileFetch.Missing).endsDownload)
    }

    // --- tileFailure ---

    @Test
    fun `the reason says what went wrong and what to do`() {
        val pause = "The map server asked for a pause."
        assertEquals("$pause Try again in about 1 min.", tileFailure(429, 1_000).text)
        assertEquals("$pause Try again in about 2 min.", tileFailure(503, 61_000).text)
        assertEquals("$pause Try again later.", tileFailure(429, null).text)
        assertEquals("$pause Try again later.", tileFailure(429, 0).text)
        assertEquals("$pause Try again later.", tileFailure(429, Long.MAX_VALUE).text)
        assertEquals(
            "The map server could not be reached. Check the internet connection and try again.",
            tileFailure(null, null).text
        )
        assertEquals(
            "The map server has a problem (HTTP 503). Try again later.",
            tileFailure(503, null).text
        )
        assertEquals(
            "The map server did not send a map image. Try again later.",
            tileFailure(200, null).text
        )
        assertEquals(
            "The map server does not provide them (HTTP 404). Choose a lower maximum zoom or " +
                "another map source.",
            tileFailure(404, 1_000).text
        )
    }

    @Test
    fun `the user is told which missing tiles the app keeps trying to get`() {
        val refused = tileFailure(404, null)
        assertEquals(refused.text, missingTilesReason(refused, failed = 3, pending = 0))
        assertEquals(
            "${refused.cause} OpenHiker keeps trying to get 1 of them in the background.",
            missingTilesReason(refused, failed = 3, pending = 1)
        )
        val busy = tileFailure(503, null)
        assertEquals(
            "${busy.cause} OpenHiker keeps trying to get them in the background.",
            missingTilesReason(busy, failed = 3, pending = 3)
        )
    }

    @Test
    fun `only a refused tile is not worth another try`() {
        listOf(null, 200, 408, 429, 503).forEach { assertTrue("$it", tileFailure(it, null).mayChange) }
        listOf(403, 404).forEach { assertFalse("$it", tileFailure(it, null).mayChange) }
    }

    @Test
    fun `cancelling the fetch cancels its request`() = runBlocking {
        val silent = MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE)
        server.enqueue(silent)
        val job = launch(Dispatchers.IO) {
            fetchTileWithRetry(client, server.url("/8/1/2.png").toString(), TileServerGate(startIntervalMs = 50))
        }
        assertNotNull(server.takeRequest(5, TimeUnit.SECONDS))

        job.cancelAndJoin()

        // Without the cancel the request would run until the client's 10 s read timeout
        withTimeout(5_000) { while (client.dispatcher.runningCallsCount() > 0) delay(10) }
    }
}
