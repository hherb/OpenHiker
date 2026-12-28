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
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.net.InetAddress
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.TimeUnit

/**
 * Tests the tile HTTP client as a whole, with OkHttp's real disk cache and a local
 * web server: what is cached and for how long, what an only-if-cached request gets,
 * and what the browse client shares with the download client.
 */
class TileHttpClientTest {

    @get:Rule
    val cacheDir = TemporaryFolder()

    @get:Rule
    val server = MockWebServer()

    private var localTile: (String, TileCoordinate) -> ByteArray? = { _, _ -> null }
    private lateinit var client: OkHttpClient
    private lateinit var tileUrl: String

    /** The eight bytes every PNG file starts with, and two more. */
    private val png = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 1, 2)

    /** Resolves every host name to this machine, so made-up subdomains reach [server]. */
    private val loopbackDns = object : Dns {
        override fun lookup(hostname: String): List<InetAddress> =
            listOf(InetAddress.getLoopbackAddress())
    }

    /** Builds the client for a tile server that is the local web server. */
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
        .setHeader("Content-Type", "image/png")
        .setHeader("Cache-Control", "max-age=60")
        .setHeader("Date", httpDate(ageDays))

    /** The time [ageDays] ago, as an HTTP `Date` header value. */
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
        server.enqueue(tile("second"))

        assertEquals(200 to "first", get())
        assertEquals(200 to "first", get())
        assertEquals(1, server.requestCount)
        assertTrue(server.takeRequest().getHeader("User-Agent")!!.startsWith("OpenHiker-Android"))
    }

    @Test
    fun `the server's short lifetime is extended to 30 days`() {
        server.enqueue(tile("first", ageDays = 29))
        server.enqueue(tile("second"))

        get()

        assertEquals(200 to "first", get())
        assertEquals(1, server.requestCount)
    }

    @Test
    fun `a tile is cached even if the server forbids it`() {
        server.enqueue(
            tile("first")
                .setHeader("Cache-Control", "no-store")
                .setHeader("Pragma", "no-cache")
        )
        server.enqueue(tile("second"))

        get()

        assertEquals(200 to "first", get())
        assertEquals(1, server.requestCount)
    }

    @Test
    fun `a tile asked for on any subdomain is cached once`() {
        val port = server.port
        val subdomainServer = TileServer(
            id = "s",
            displayName = "Subdomains",
            urlTemplate = "http://{s}.tiles.test:$port/{z}/{x}/{y}.png",
            subdomains = listOf("a", "b", "c"),
            attribution = ""
        )
        val subdomainClient = buildTileClient(
            cacheDir = cacheDir.newFolder(),
            maxRequests = 18,
            maxRequestsPerHost = 6,
            localTile = { _, _ -> null },
            servers = listOf(subdomainServer)
        ).newBuilder().dns(loopbackDns).build()
        server.enqueue(tile("first"))
        server.enqueue(tile("second"))

        val bodies = listOf("a", "b").map { subdomain ->
            val url = "http://$subdomain.tiles.test:$port/15/17421/11489.png"
            subdomainClient.newCall(Request.Builder().url(url).build()).execute()
                .use { it.body!!.string() }
        }

        assertEquals(listOf("first", "first"), bodies)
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
        server.enqueue(tile("third"))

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
        assertEquals(client.networkInterceptors, browse.networkInterceptors)
        assertNotSame(client.dispatcher, browse.dispatcher)
        assertEquals(6, client.dispatcher.maxRequestsPerHost)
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
    fun `an empty tile is not cached`() {
        server.enqueue(tile(""))
        server.enqueue(tile("").removeHeader("Content-Length").setChunkedBody("", 1))
        server.enqueue(tile("back"))

        assertEquals(200 to "", get())
        assertEquals(200 to "", get())
        assertEquals(200 to "back", get())
        assertEquals(3, server.requestCount)
    }

    @Test
    fun `a page sent with status 200 is not cached`() {
        server.enqueue(tile("<html>error</html>").setHeader("Content-Type", "text/html"))
        server.enqueue(tile("back"))

        assertEquals(200 to "<html>error</html>", get())
        assertEquals(200 to "back", get())
        assertEquals(2, server.requestCount)
    }

    @Test
    fun `an answer the server calls an image is a tile`() {
        assertTrue(isTileImage("image/jpeg", byteArrayOf(1, 2, 3)))
        assertTrue(isTileImage("IMAGE/PNG", byteArrayOf(1, 2, 3)))
    }

    @Test
    fun `an answer that starts like a PNG file is a tile whatever the server calls it`() {
        assertTrue(isTileImage(null, png))
        assertTrue(isTileImage("application/octet-stream", png))
    }

    @Test
    fun `a page, a cut-off PNG signature and an empty answer are not tiles`() {
        val page = "<html>error</html>".toByteArray()
        assertFalse(isTileImage("text/html; charset=utf-8", page))
        assertFalse(isTileImage("application/json", page))
        assertFalse(isTileImage(null, page))
        assertFalse(isTileImage(null, png.copyOf(4)))
        assertFalse(isTileImage("image/png", ByteArray(0)))
    }

    @Test
    fun `an error whose body breaks off keeps its status and Retry-After`() {
        server.enqueue(
            tile("x".repeat(100_000)).setResponseCode(429)
                .setHeader("Retry-After", "3600")
                .setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY)
        )

        client.newCall(Request.Builder().url(tileUrl).build()).execute().use {
            assertEquals(429, it.code)
            assertEquals("3600", it.header("Retry-After"))
        }
    }

    @Test
    fun `a Retry-After too large for OkHttp does not break the request`() {
        server.enqueue(tile("busy").setResponseCode(503).setHeader("Retry-After", "9999999999"))

        assertEquals(503 to "busy", get())
        assertEquals(1, server.requestCount)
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
