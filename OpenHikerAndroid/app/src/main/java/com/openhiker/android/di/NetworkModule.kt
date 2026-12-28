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

import android.content.Context
import com.openhiker.android.data.db.tiles.RegionTileLookup
import com.openhiker.android.data.db.tiles.openRegionStore
import com.openhiker.android.data.repository.RegionRepository
import com.openhiker.android.service.map.LocalTileInterceptor
import com.openhiker.core.geo.TileCoordinate
import com.openhiker.core.model.TileServer
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import okhttp3.Cache
import okhttp3.CacheControl
import okhttp3.Dispatcher
import okhttp3.OkHttpClient
import okhttp3.Response
import okhttp3.logging.HttpLoggingInterceptor
import java.io.File
import java.net.HttpURLConnection
import java.util.concurrent.TimeUnit
import javax.inject.Qualifier
import javax.inject.Singleton

/**
 * Qualifier for the tile download OkHttp client.
 * Uses a separate client with higher concurrency limits for batch tile downloads.
 */
@Qualifier
@Retention(AnnotationRetention.BINARY)
annotation class TileDownloadClient

/**
 * Qualifier for the OkHttp client MapLibre uses to load tiles while browsing the map.
 * Shares the tile cache and the downloaded-region lookup with [TileDownloadClient].
 */
@Qualifier
@Retention(AnnotationRetention.BINARY)
annotation class TileBrowseClient

/**
 * Qualifier for the general-purpose OkHttp client.
 * Used for API calls (GitHub, Overpass, elevation data).
 */
@Qualifier
@Retention(AnnotationRetention.BINARY)
annotation class GeneralClient

/** User-Agent header value identifying OpenHiker to tile servers. */
private const val USER_AGENT =
    "OpenHiker-Android/1.0 (hiking app; https://github.com/hherb/OpenHiker)"

/**
 * Maximum concurrent requests for tile downloads: [TILE_MAX_REQUESTS_PER_HOST] for each
 * of the three subdomains OpenTopoMap and CyclOSM have (OpenStreetMap has one host and
 * so stays at 6), the same ceiling the iOS downloader uses.
 */
private const val TILE_MAX_REQUESTS = 18

/** Maximum concurrent requests per host for tile downloads. */
private const val TILE_MAX_REQUESTS_PER_HOST = 6

/** Maximum concurrent requests per host while browsing: MapLibre's own default. */
private const val BROWSE_MAX_REQUESTS_PER_HOST = 20

/** Connect and read timeout in seconds while browsing: MapLibre's own default. */
private const val BROWSE_TIMEOUT_SECONDS = 10L

/** Name of the tile HTTP cache directory inside the app's cache directory. */
private const val TILE_CACHE_DIR = "tile_http_cache"

/** Maximum size of the tile HTTP cache in bytes (250 MB). */
private const val TILE_CACHE_MAX_BYTES = 250L * 1024L * 1024L

/**
 * How long a cached tile is used before it is fetched again, in days. Tile servers
 * ask for 1 to 7; trail maps change slowly, and a longer life spares the servers.
 */
private const val TILE_CACHE_MAX_AGE_DAYS = 30

/** The eight bytes every PNG file starts with. */
private val PNG_SIGNATURE = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)

/** How a `Content-Type` that names an image starts. */
private const val IMAGE_CONTENT_TYPE_PREFIX = "image/"

/** Connection timeout in seconds for general HTTP calls and tile downloads. */
private const val CONNECT_TIMEOUT_SECONDS = 30L

/** Read timeout in seconds for general HTTP calls and tile downloads. */
private const val READ_TIMEOUT_SECONDS = 60L

/**
 * Builds the OkHttp client that map tiles are loaded with.
 *
 * A tile request is answered in this order: a downloaded region of the same tile
 * server ([localTile]), then the disk cache in [cacheDir], then the network, whose
 * answer is stored in the cache. See [LocalTileInterceptor].
 *
 * @param cacheDir Directory for the HTTP disk cache.
 * @param maxRequests Maximum number of requests in flight at once.
 * @param maxRequestsPerHost Maximum number of requests in flight to one host.
 * @param localTile Returns a tile from a downloaded region, or null if none has it.
 * @param servers The tile servers whose requests get this treatment.
 * @return The configured client.
 */
internal fun buildTileClient(
    cacheDir: File,
    maxRequests: Int,
    maxRequestsPerHost: Int,
    localTile: (serverId: String, tile: TileCoordinate) -> ByteArray?,
    servers: List<TileServer> = TileServer.ALL
): OkHttpClient {
    val dispatcher = Dispatcher().apply {
        this.maxRequests = maxRequests
        this.maxRequestsPerHost = maxRequestsPerHost
    }

    return OkHttpClient.Builder()
        .dispatcher(dispatcher)
        .cache(Cache(cacheDir, TILE_CACHE_MAX_BYTES))
        .connectTimeout(CONNECT_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .readTimeout(READ_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .addInterceptor { chain ->
            val request = chain.request().newBuilder()
                .header("User-Agent", USER_AGENT)
                .build()
            chain.proceed(request)
        }
        .addInterceptor(LocalTileInterceptor(localTile, servers))
        .addNetworkInterceptor { chain ->
            withTileCacheLifetime(withSafeRetryAfter(chain.proceed(chain.request())), servers)
        }
        .build()
}

/**
 * Whether the body of a successful answer to a tile request is a tile image.
 *
 * A server or its CDN may send an error page with status 200. Kept as a tile, it would
 * leave a hole in the map: for 30 days in the disk cache, and for good in a downloaded
 * region (#142). So the body counts as a tile only if the server calls it an image, or
 * if it starts like a PNG file, the format of all three tile servers. The second rule
 * keeps the tiles of a server that sends no `Content-Type`. Same rule as Apple's
 * `TileDownloader.isTileImage`.
 *
 * @param contentType The answer's `Content-Type` header, or null if it has none.
 * @param start The body, or at least its first eight bytes.
 * @return True if the body may be kept as a tile. Always false for an empty body.
 */
internal fun isTileImage(contentType: String?, start: ByteArray): Boolean =
    start.isNotEmpty() && (
        contentType?.startsWith(IMAGE_CONTENT_TYPE_PREFIX, ignoreCase = true) == true ||
            // copyOf pads a shorter body with zeros, which never equal the signature
            start.copyOf(PNG_SIGNATURE.size).contentEquals(PNG_SIGNATURE)
        )

/**
 * Replaces a tile response's cache lifetime with the app's own.
 *
 * A tile that arrived (200) or was confirmed unchanged (304) is kept for
 * [TILE_CACHE_MAX_AGE_DAYS], whatever the server asked for. Any other answer to a
 * tile request (an empty tile, a page sent with status 200, not found, rate limited,
 * server error) is not stored at all, so the next request asks the server again.
 * Responses that are not tiles are left alone.
 *
 * @param response A response fresh from the network.
 * @param servers The tile servers whose responses are treated as tiles.
 * @return The response, with its `Cache-Control` header replaced and any `Pragma`
 *   header removed if it is a tile.
 */
private fun withTileCacheLifetime(response: Response, servers: List<TileServer>): Response {
    TileServer.parseTileUrl(response.request.url.toString(), servers) ?: return response

    val isTile = when (response.code) {
        // Peeking also finds an empty tile whose length the server does not announce,
        // and reads no more of the tile than the check needs
        HttpURLConnection.HTTP_OK -> isTileImage(
            response.header("Content-Type"),
            response.peekBody(PNG_SIGNATURE.size.toLong()).bytes()
        )
        HttpURLConnection.HTTP_NOT_MODIFIED -> true
        else -> false
    }
    val cacheControl = if (isTile) {
        CacheControl.Builder().maxAge(TILE_CACHE_MAX_AGE_DAYS, TimeUnit.DAYS).build()
    } else {
        CacheControl.Builder().noStore().build()
    }
    return response.newBuilder()
        .header("Cache-Control", cacheControl.toString())
        // OkHttp reads Pragma as it reads Cache-Control, so a "no-cache" there would win
        .removeHeader("Pragma")
        .build()
}

/**
 * Caps a `Retry-After` that does not fit an Int.
 *
 * OkHttp 4.12 parses the header of a 408 or 503 as an Int and throws an uncaught
 * `NumberFormatException` on its own thread, which ends the app, if it is larger.
 *
 * @param response A response fresh from the network.
 * @return The response, with an oversized number of seconds replaced by the largest Int.
 */
private fun withSafeRetryAfter(response: Response): Response {
    val value = response.header("Retry-After") ?: return response
    val tooLarge = value.all(Char::isDigit) && value.toIntOrNull() == null
    if (!tooLarge) return response
    return response.newBuilder().header("Retry-After", Int.MAX_VALUE.toString()).build()
}

/**
 * Hilt module providing network-related dependencies.
 *
 * Provides three OkHttp clients:
 * - [TileDownloadClient]: Optimized for concurrent tile downloads with higher limits
 * - [TileBrowseClient]: The same tile handling, with limits suited to map browsing
 * - [GeneralClient]: Standard client for API calls with logging
 *
 * All clients include the OpenHiker User-Agent header for tile server compliance.
 */
@Module
@InstallIn(SingletonComponent::class)
object NetworkModule {

    /**
     * Provides the lookup that finds tiles in the regions the user has downloaded.
     *
     * It reads the region list from [RegionRepository] on every lookup, so regions
     * downloaded or deleted while the app runs are picked up without further wiring.
     * The repository reads the list from disk on the first lookup, so the first tile
     * request of a session already finds the regions.
     */
    @Provides
    @Singleton
    fun provideRegionTileLookup(regionRepository: RegionRepository): RegionTileLookup =
        RegionTileLookup(
            regions = { regionRepository.regionsForTileLookup() },
            open = { region -> openRegionStore(regionRepository.mbtilesPath(region.id)) }
        )

    /**
     * Provides the OkHttp client for batch tile downloads.
     *
     * See [buildTileClient] for what it does before going to the network. Has
     * increased concurrency limits (18 requests, 6 per host) to download tiles
     * efficiently while respecting server limits. The download service keeps this
     * many requests in flight and handles rate limiting (50ms between request
     * starts) itself.
     */
    @Provides
    @Singleton
    @TileDownloadClient
    fun provideTileDownloadClient(
        @ApplicationContext context: Context,
        regionTileLookup: RegionTileLookup
    ): OkHttpClient = buildTileClient(
        cacheDir = File(context.cacheDir, TILE_CACHE_DIR),
        maxRequests = TILE_MAX_REQUESTS,
        maxRequestsPerHost = TILE_MAX_REQUESTS_PER_HOST,
        localTile = regionTileLookup::tile
    )

    /**
     * Provides the OkHttp client MapLibre loads browse tiles with.
     *
     * Derived from the download client, so browsing shares its disk cache, its
     * downloaded-region lookup and its connections. It has its own dispatcher with
     * MapLibre's usual per-host limit, so the map neither loads fewer tiles at once
     * than MapLibre would by default nor queues behind a running region download, and
     * MapLibre's usual short timeouts, so on a weak signal a tile fails over to its
     * cached copy quickly instead of after the download's long timeouts.
     */
    @Provides
    @Singleton
    @TileBrowseClient
    fun provideTileBrowseClient(@TileDownloadClient downloadClient: OkHttpClient): OkHttpClient =
        downloadClient.newBuilder()
            .dispatcher(Dispatcher().apply { maxRequestsPerHost = BROWSE_MAX_REQUESTS_PER_HOST })
            .connectTimeout(BROWSE_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .readTimeout(BROWSE_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .build()

    /**
     * Provides a general-purpose OkHttp client for API calls.
     *
     * Includes debug logging interceptor and standard timeout configuration.
     * Used for GitHub API, Overpass API, and elevation data downloads.
     */
    @Provides
    @Singleton
    @GeneralClient
    fun provideGeneralClient(): OkHttpClient {
        val loggingInterceptor = HttpLoggingInterceptor().apply {
            level = HttpLoggingInterceptor.Level.BASIC
        }

        return OkHttpClient.Builder()
            .connectTimeout(CONNECT_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .readTimeout(READ_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .addInterceptor { chain ->
                val request = chain.request().newBuilder()
                    .header("User-Agent", USER_AGENT)
                    .build()
                chain.proceed(request)
            }
            .addInterceptor(loggingInterceptor)
            .build()
    }
}
