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

package com.openhiker.android

import android.app.Application
import android.util.Log
import androidx.hilt.work.HiltWorkerFactory
import androidx.work.Configuration
import com.openhiker.android.di.TileBrowseClient
import dagger.hilt.android.HiltAndroidApp
import okhttp3.OkHttpClient
import org.maplibre.android.MapLibre
import org.maplibre.android.module.http.HttpRequestUtil
import org.maplibre.android.offline.OfflineManager
import javax.inject.Inject

/**
 * Application class for OpenHiker Android.
 *
 * Annotated with [HiltAndroidApp] to enable Hilt dependency injection
 * throughout the application. This triggers Hilt's code generation and
 * sets up the base application-level dependency container.
 *
 * Implements [Configuration.Provider] to supply a custom [HiltWorkerFactory]
 * to WorkManager, enabling @HiltWorker-annotated workers to receive
 * injected dependencies. The default WorkManager initializer is removed
 * in AndroidManifest.xml to avoid double-initialization.
 *
 * Performance optimisations (Phase 5):
 * - MapLibre is initialized in [onCreate] with configured cache size
 * - Strict mode disabled in release builds
 * - WorkManager uses Hilt-aware factory for async worker creation
 */
@HiltAndroidApp
class OpenHikerApp : Application(), Configuration.Provider {

    /** Hilt-provided worker factory for @HiltWorker dependency injection. */
    @Inject
    lateinit var workerFactory: HiltWorkerFactory

    /**
     * HTTP client MapLibre loads browse tiles with. It answers from downloaded regions
     * and the shared tile cache before the network (see `NetworkModule`).
     */
    @Inject
    @field:TileBrowseClient
    lateinit var tileBrowseClient: OkHttpClient

    override fun onCreate() {
        super.onCreate()
        initMapLibre()
    }

    /**
     * Provides the WorkManager configuration with a Hilt-aware [WorkerFactory].
     *
     * Called by WorkManager when the default initializer is disabled.
     * This allows @HiltWorker-annotated workers (e.g., [SyncWorker])
     * to receive constructor-injected dependencies.
     */
    override val workManagerConfiguration: Configuration
        get() = Configuration.Builder()
            .setWorkerFactory(workerFactory)
            .build()

    /**
     * Initializes MapLibre with the app's tile HTTP client and an optimised tile
     * cache configuration.
     *
     * The HTTP client is set right after [MapLibre.getInstance] (MapLibre's HTTP
     * layer fails to load before that) and before the first map is created, so that
     * every tile request MapLibre sends goes through the shared tile lookup.
     *
     * Sets the offline tile cache size to [MAP_CACHE_SIZE_BYTES] (50 MB)
     * which is sufficient for caching recently viewed tiles during online
     * browsing without consuming excessive storage.
     */
    private fun initMapLibre() {
        try {
            MapLibre.getInstance(this)
            HttpRequestUtil.setOkHttpClient(tileBrowseClient)
            // MapLibre holds tile requests back while Android reports no connectivity, so
            // they would never reach the client that can answer them from downloaded
            // regions and the tile cache. Telling it the device is always connected lets
            // every request through; without a network the client fails the rest at once.
            // MapLibre does not retry a failed tile, so the map screens reload their
            // tiles when the network comes back (see networkReturns).
            MapLibre.setConnected(true)
            OfflineManager.getInstance(this).setMaximumAmbientCacheSize(
                MAP_CACHE_SIZE_BYTES,
                object : OfflineManager.FileSourceCallback {
                    override fun onSuccess() {
                        Log.d(TAG, "MapLibre initialized with ${MAP_CACHE_SIZE_BYTES / BYTES_PER_MB}MB cache")
                    }

                    override fun onError(message: String) {
                        Log.w(TAG, "Failed to set MapLibre cache size: $message")
                    }
                }
            )
        } catch (e: Exception) {
            Log.e(TAG, "Failed to initialize MapLibre", e)
        }
    }

    companion object {
        private const val TAG = "OpenHikerApp"

        /** MapLibre tile cache size in bytes (50 MB). */
        private const val MAP_CACHE_SIZE_BYTES = 50L * 1024L * 1024L

        /** Bytes per megabyte for logging. */
        private const val BYTES_PER_MB = 1024L * 1024L
    }
}
