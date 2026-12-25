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

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import okhttp3.Headers.Companion.headersOf
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test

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

    private val client = OkHttpClient()

    /** A response with [code] and no body. */
    private fun status(code: Int): MockResponse = MockResponse().setResponseCode(code)

    /** Queues [responses] and fetches a tile from the local server. */
    private suspend fun fetch(vararg responses: MockResponse): String? {
        responses.forEach(server::enqueue)
        return fetchTileWithRetry(client, server.url("/8/1/2.png").toString())?.decodeToString()
    }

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
        assertEquals(120_000L, retryAfterMs(headersOf("Retry-After", " 120 "), nowMs = 0))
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
        assertEquals("tile", fetch(MockResponse().setBody("tile")))
        assertEquals(0L, currentTime)
    }

    @Test
    fun `a missing tile is asked for once`() = runTest {
        assertNull(fetch(status(404), MockResponse().setBody("never asked for")))
        assertEquals(1, server.requestCount)
        assertEquals(0L, currentTime)
    }

    @Test
    fun `a forbidden tile is asked for once`() = runTest {
        assertNull(fetch(status(403), MockResponse().setBody("never asked for")))
        assertEquals(1, server.requestCount)
    }

    @Test
    fun `server errors are retried with a doubling wait`() = runTest {
        assertEquals("tile", fetch(status(503), status(500), MockResponse().setBody("tile")))
        assertEquals(3, server.requestCount)
        assertEquals(6_000L, currentTime)
    }

    @Test
    fun `a tile that fails four times is given up`() = runTest {
        val late = MockResponse().setBody("late")
        assertNull(fetch(status(500), status(500), status(500), status(500), late))
        assertEquals(4, server.requestCount)
        assertEquals(14_000L, currentTime)
    }

    @Test
    fun `an empty tile is retried`() = runTest {
        assertEquals("tile", fetch(MockResponse(), MockResponse().setBody("tile")))
        assertEquals(2_000L, currentTime)
    }

    @Test
    fun `a dropped connection is retried`() = runTest {
        val dropped = MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AT_START)
        assertEquals("tile", fetch(dropped, MockResponse().setBody("tile")))
        assertEquals(2_000L, currentTime)
    }

    @Test
    fun `the server's Retry-After is waited out`() = runTest {
        val busy = status(429).setHeader("Retry-After", "5")
        assertEquals("tile", fetch(busy, MockResponse().setBody("tile")))
        assertEquals(5_000L, currentTime)
    }

    @Test
    fun `a server that asks for a long pause is not asked again`() = runTest {
        val busy = status(429).setHeader("Retry-After", "3600")
        assertNull(fetch(busy, MockResponse().setBody("never asked for")))
        assertEquals(1, server.requestCount)
        assertEquals(0L, currentTime)
    }
}
