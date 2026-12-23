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

package com.openhiker.android.di

import com.openhiker.core.geo.TileCoordinate
import com.openhiker.core.model.TileServer
import okhttp3.CacheControl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.TimeUnit

class TileHttpClientTest {

    @get:Rule
    val cacheDir = TemporaryFolder()

    @get:Rule
    val server = MockWebServer()

    private var localTile: (String, TileCoordinate) -> ByteArray? = { _, _ -> null }
    private lateinit var client: OkHttpClient
    private lateinit var tileUrl: String

    @Before
    fun setUp() {
        val testServer = TileServer(
            id = "t",
            displayName = "Test",
            urlTemplate = server.url("/").toString() + "{z}/{x}/{y}.png",
            subdomains = emptyList(),
            attribution = ""
        )
        tileUrl = testServer.buildTileUrl(x = 17421, y = 11489, z = 15)
        client = buildTileClient(
            cacheDir = cacheDir.root,
            maxRequests = 18,
            maxRequestsPerHost = 6,
            localTile = { serverId, tile -> localTile(serverId, tile) },
            servers = listOf(testServer)
        )
    }

    /** A tile response the server allows to be cached for one minute, sent [ageDays] ago. */
    private fun tile(body: String, ageDays: Long = 0): MockResponse = MockResponse()
        .setBody(body)
        .setHeader("Cache-Control", "max-age=60")
        .setHeader("Date", httpDate(ageDays))

    private fun httpDate(ageDays: Long): String =
        SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss 'GMT'", Locale.US)
            .apply { timeZone = TimeZone.getTimeZone("GMT") }
            .format(Date(System.currentTimeMillis() - TimeUnit.DAYS.toMillis(ageDays)))

    /** Fetches [url] and returns the status code and the body, read to the end so it is cached. */
    private fun get(url: String = tileUrl, cacheControl: CacheControl? = null): Pair<Int, String> {
        val request = Request.Builder().url(url)
        if (cacheControl != null) request.cacheControl(cacheControl)
        return client.newCall(request.build()).execute().use { it.code to it.body!!.string() }
    }

    @Test
    fun `a fresh tile is served from the cache`() {
        server.enqueue(tile("first"))

        assertEquals(200 to "first", get())
        assertEquals(200 to "first", get())
        assertEquals(1, server.requestCount)
    }

    @Test
    fun `the server's short lifetime is extended to 30 days`() {
        server.enqueue(tile("first", ageDays = 2))

        get()

        assertEquals(200 to "first", get())
        assertEquals(1, server.requestCount)
    }

    @Test
    fun `a tile older than 30 days is fetched again`() {
        server.enqueue(tile("first", ageDays = 31))
        server.enqueue(tile("second"))

        get()

        assertEquals(200 to "second", get())
        assertEquals(2, server.requestCount)
    }

    @Test
    fun `a revalidated tile keeps the 30 day lifetime`() {
        server.enqueue(tile("first", ageDays = 31).setHeader("ETag", "\"v1\""))
        server.enqueue(
            MockResponse().setResponseCode(304)
                .setHeader("Cache-Control", "max-age=60")
                .setHeader("Date", httpDate(ageDays = 2))
        )

        get()
        get()

        assertEquals(200 to "first", get())
        assertEquals(2, server.requestCount)
    }

    @Test
    fun `an expired tile is still used when the server is down`() {
        server.enqueue(tile("first", ageDays = 31))
        get()

        server.shutdown()

        assertEquals(200 to "first", get())
    }

    @Test
    fun `an expired tile is still used when the server answers with an error`() {
        server.enqueue(tile("first", ageDays = 31))
        server.enqueue(MockResponse().setResponseCode(503))
        get()

        assertEquals(200 to "first", get())
        assertEquals(2, server.requestCount)
    }

    @Test
    fun `the browse client keeps the cache but has its own limits`() {
        val browse = NetworkModule.provideTileBrowseClient(client)

        assertEquals(client.cache, browse.cache)
        assertEquals(client.interceptors, browse.interceptors)
        assertEquals(20, browse.dispatcher.maxRequestsPerHost)
        assertEquals(10_000, browse.connectTimeoutMillis)
        assertEquals(10_000, browse.readTimeoutMillis)
    }

    @Test
    fun `an error response is not cached`() {
        server.enqueue(tile("gone").setResponseCode(404))
        server.enqueue(tile("back"))

        assertEquals(404 to "gone", get())
        assertEquals(200 to "back", get())
        assertEquals(2, server.requestCount)
    }

    @Test
    fun `an only-if-cached request misses with 504 and hits after a fetch`() {
        val onlyIfCached = CacheControl.Builder().onlyIfCached().build()
        server.enqueue(tile("first"))

        assertEquals(504, get(cacheControl = onlyIfCached).first)
        get()

        assertEquals(200 to "first", get(cacheControl = onlyIfCached))
        assertEquals(1, server.requestCount)
    }

    @Test
    fun `an only-if-cached request does not accept a tile older than 30 days`() {
        server.enqueue(tile("first", ageDays = 31))
        get()

        assertEquals(504, get(cacheControl = CacheControl.Builder().onlyIfCached().build()).first)
    }

    @Test
    fun `a local tile needs no server`() {
        val bytes = byteArrayOf(1, 2, 3)
        localTile = { _, _ -> bytes }

        val body = client.newCall(Request.Builder().url(tileUrl).build()).execute()
            .use { it.body!!.bytes() }

        assertArrayEquals(bytes, body)
        assertEquals(0, server.requestCount)
    }

    @Test
    fun `a response that is not a tile keeps the server's cache lifetime`() {
        val other = server.url("/style.json").toString()
        server.enqueue(tile("first", ageDays = 2))
        server.enqueue(tile("second"))

        get(other)

        assertEquals(200 to "second", get(other))
        assertEquals(2, server.requestCount)
    }
}
