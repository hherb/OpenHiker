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
 * 3. If the network fails, a cached copy is used even if it has expired.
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

    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        val (server, tile) = TileServer.parseTileUrl(request.url.toString(), servers)
            ?: return chain.proceed(request)

        val local = try {
            localTile(server.id, tile)
        } catch (e: Exception) {
            Log.w(TAG, "Local tile lookup failed, using the network: ${e.message}")
            null
        }
        if (local != null) return localResponse(request, local)

        val canonical = request.newBuilder()
            .url(server.buildTileUrl(tile.x, tile.y, tile.z))
            .build()
        return try {
            chain.proceed(canonical)
        } catch (e: IOException) {
            val cached = chain.proceed(
                canonical.newBuilder().cacheControl(CacheControl.FORCE_CACHE).build()
            )
            // 504 is how the HTTP cache says "nothing cached": report the real failure
            if (cached.code == HttpURLConnection.HTTP_GATEWAY_TIMEOUT) {
                cached.close()
                throw e
            }
            cached
        }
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
