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

import android.util.Log
import com.openhiker.core.geo.TileCoordinate
import com.openhiker.core.model.TileServer
import okhttp3.CacheControl
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import java.io.IOException
import java.net.HttpURLConnection

/**
 * Answers map tile requests from tiles the device already has, before the network.
 *
 * Installed on the tile HTTP client that both MapLibre (browsing) and the region
 * download use, so both get the same behaviour:
 *
 * 1. A tile that a downloaded region supplies is returned at once, with no request.
 * 2. Otherwise the request goes on to the HTTP cache and the network, on the
 *    subdomain [TileServer.buildTileUrl] picks for that tile. Callers pick subdomains
 *    in different ways; without this the same tile would be cached under several
 *    URLs and browsing and downloading would not share it.
 * 3. If the network fails or the server answers with an error, a cached copy is
 *    used even if it has expired.
 *
 * Requests that are not tile requests of one of [servers] pass through untouched.
 *
 * @param localTile Returns a tile from a downloaded region of the given tile server,
 *   or null if none has it.
 * @param servers The tile servers whose requests are handled.
 */
class LocalTileInterceptor(
    private val localTile: (serverId: String, tile: TileCoordinate) -> ByteArray?,
    private val servers: List<TileServer> = TileServer.ALL
) : Interceptor {

    /** Answers one request as the class description sets out. */
    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        val (server, tile) = TileServer.parseTileUrl(request.url.toString(), servers)
            ?: return chain.proceed(request)

        val local = try {
            localTile(server.id, tile)
        } catch (e: Exception) {
            Log.w(TAG, "Local lookup of tile $tile (${server.id}) failed, using the network", e)
            null
        }
        if (local != null) return localResponse(request, local)

        val canonical = request.newBuilder()
            .url(server.buildTileUrl(tile.x, tile.y, tile.z))
            .build()
        val response = try {
            chain.proceed(canonical)
        } catch (e: IOException) {
            return cachedCopy(chain, canonical, "network failed: $e") ?: throw e
        }
        // An only-if-cached request has already been answered by the cache (504 means
        // not cached); asking the cache again would change nothing.
        if (response.isSuccessful || request.cacheControl.onlyIfCached) return response

        // OkHttp allows one open response per call, so the error response is closed
        // before the cache is asked; its body is kept in case there is no cached copy.
        val errorBody = try {
            response.use { it.peekBody(Long.MAX_VALUE) }
        } catch (e: IOException) {
            // The caller needs the status and Retry-After more than the error's text
            Log.d(TAG, "Error body of ${request.url} (HTTP ${response.code}) broke off: $e")
            ByteArray(0).toResponseBody()
        }
        return cachedCopy(chain, canonical, "HTTP ${response.code}")
            ?: response.newBuilder().body(errorBody).build()
    }

    /**
     * Returns the cached copy of a tile, even an expired one, for when the server
     * cannot be reached or answers with an error.
     *
     * @param chain The interceptor chain of the failed request.
     * @param request The tile request that failed.
     * @param reason Why the request failed, for the log.
     * @return The cached response, or null if the tile is not in the cache.
     */
    private fun cachedCopy(chain: Interceptor.Chain, request: Request, reason: String): Response? {
        val cached = chain.proceed(
            request.newBuilder().cacheControl(CacheControl.FORCE_CACHE).build()
        )
        // 504 is how the HTTP cache says "nothing cached"
        if (cached.code == HttpURLConnection.HTTP_GATEWAY_TIMEOUT) {
            cached.close()
            return null
        }
        Log.d(TAG, "Using the cached copy of ${request.url} ($reason)")
        return cached
    }

    /** Wraps tile data from a downloaded region as a successful HTTP response. */
    private fun localResponse(request: Request, data: ByteArray): Response =
        Response.Builder()
            .request(request)
            .protocol(Protocol.HTTP_1_1)
            .code(HttpURLConnection.HTTP_OK)
            .message("OK")
            .body(data.toResponseBody(TILE_MEDIA_TYPE))
            .build()

    private companion object {
        const val TAG = "LocalTileInterceptor"

        /** Content type of the raster tiles all supported servers deliver. */
        val TILE_MEDIA_TYPE = "image/png".toMediaType()
    }
}
