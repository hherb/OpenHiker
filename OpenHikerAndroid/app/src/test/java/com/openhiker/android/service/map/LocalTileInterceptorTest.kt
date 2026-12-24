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

package com.openhiker.android.service.map

import com.openhiker.core.geo.TileCoordinate
import okhttp3.CacheControl
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

/**
 * Tests [LocalTileInterceptor] on its own: a second interceptor stands in for the
 * HTTP cache and the network, so the tests see exactly what it sends on.
 */
class LocalTileInterceptorTest {

    private val tile = TileCoordinate(x = 17421, y = 11489, z = 15)
    private val tileUrl = "https://a.tile.opentopomap.org/15/17421/11489.png"

    private var lookups = 0
    private var localTile: (String, TileCoordinate) -> ByteArray? = { _, _ -> null }

    /** Requests that got past the interceptor, in order. */
    private val sent = mutableListOf<Request>()
    private var network: (Request) -> Response = { respond(it, "net") }

    // The second interceptor stands in for the cache and the network: nothing leaves the JVM.
    private val client = OkHttpClient.Builder()
        .addInterceptor(
            LocalTileInterceptor({ serverId, coordinate ->
                lookups++
                localTile(serverId, coordinate)
            })
        )
        .addInterceptor { chain ->
            sent += chain.request()
            network(chain.request())
        }
        .build()

    /** Builds the stand-in network's answer to [request]. */
    private fun respond(request: Request, body: String, code: Int = 200): Response =
        Response.Builder()
            .request(request)
            .protocol(Protocol.HTTP_1_1)
            .code(code)
            .message("test")
            .body(body.toResponseBody())
            .build()

    /** Sends a plain GET for [url] through the interceptor. */
    private fun get(url: String): Response =
        client.newCall(Request.Builder().url(url).build()).execute()

    @Test
    fun `a local tile is returned without going downstream`() {
        localTile = { serverId, coordinate ->
            if (serverId == "opentopomap" && coordinate == tile) "local".toByteArray() else null
        }

        val response = get(tileUrl)

        assertEquals(200, response.code)
        assertEquals("image/png", response.body?.contentType().toString())
        assertEquals("local", response.body?.string())
        assertTrue(sent.isEmpty())
    }

    @Test
    fun `a miss goes downstream on the tile's canonical subdomain`() {
        assertEquals("net", get(tileUrl).body?.string())

        assertEquals(
            listOf("https://c.tile.opentopomap.org/15/17421/11489.png"),
            sent.map { it.url.toString() }
        )
    }

    @Test
    fun `a url that is not a tile passes through untouched`() {
        val urls = listOf("https://example.com/15/17421/11489.png", "$tileUrl?v=2")

        urls.forEach { get(it).close() }

        assertEquals(urls, sent.map { it.url.toString() })
        assertEquals(0, lookups)
    }

    @Test
    fun `a lookup that throws falls through to the network`() {
        localTile = { _, _ -> throw IllegalStateException("disk error") }

        assertEquals("net", get(tileUrl).body?.string())
    }

    @Test
    fun `a network failure falls back to a cache-only retry`() {
        network = {
            if (it.cacheControl.onlyIfCached) respond(it, "stale") else throw IOException("down")
        }

        assertEquals("stale", get(tileUrl).body?.string())
        assertEquals(listOf(false, true), sent.map { it.cacheControl.onlyIfCached })
    }

    @Test
    fun `a server error falls back to a cache-only retry`() {
        network = {
            if (it.cacheControl.onlyIfCached) respond(it, "stale") else respond(it, "busy", 503)
        }

        val response = get(tileUrl)

        assertEquals(200, response.code)
        assertEquals("stale", response.body?.string())
    }

    @Test
    fun `a server error with nothing cached is passed on`() {
        network = {
            if (it.cacheControl.onlyIfCached) respond(it, "", 504) else respond(it, "busy", 503)
        }

        val response = get(tileUrl)

        assertEquals(503, response.code)
        assertEquals("busy", response.body?.string())
    }

    @Test
    fun `a cache-only request that misses is not retried`() {
        network = { respond(it, "", code = 504) }

        val response = client.newCall(
            Request.Builder().url(tileUrl)
                .cacheControl(CacheControl.Builder().onlyIfCached().build())
                .build()
        ).execute()

        assertEquals(504, response.code)
        assertEquals(1, sent.size)
    }

    @Test
    fun `a network failure with nothing cached rethrows the original error`() {
        network = {
            if (it.cacheControl.onlyIfCached) respond(it, "", 504) else throw IOException("down")
        }

        val error = assertThrows(IOException::class.java) { get(tileUrl) }

        assertEquals("down", error.message)
    }
}
