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
import android.os.SystemClock
import android.util.Log
import androidx.hilt.work.HiltWorker
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import kotlinx.coroutines.CancellationException
import java.util.concurrent.TimeUnit

/**
 * Whether a map server failed so recently that opening the app must not ask it for tiles again
 * (#153). That holds for [RegionCompletionWorker.RETRY_MINUTES] minutes. An attempt that is
 * due by then and a download the user starts still ask it.
 *
 * @param failedAtMs When a server last failed tile after tile, or null if none did.
 * @param nowMs The current time on the same clock, in milliseconds.
 */
internal fun isServerResting(failedAtMs: Long?, nowMs: Long): Boolean =
    failedAtMs != null && nowMs - failedAtMs < TimeUnit.MINUTES.toMillis(RegionCompletionWorker.RETRY_MINUTES)

/**
 * Fetches the missing tiles of incomplete regions in the background until none is left.
 *
 * WorkManager runs it only with a network, also after the app or the device was restarted.
 * After an attempt that leaves tiles missing it tries again, first after [RETRY_MINUTES]
 * minutes and then at growing intervals (up to 5 hours). WorkManager stops an attempt after
 * 10 minutes; the tiles it got are kept (see [TileDownloadService.completeRegions]) and the
 * next attempt goes on from there.
 *
 * @param context Application context.
 * @param params Worker parameters from WorkManager.
 * @param downloadService Knows which regions are incomplete and fetches their tiles.
 */
@HiltWorker
class RegionCompletionWorker @AssistedInject constructor(
    @Assisted context: Context,
    @Assisted params: WorkerParameters,
    private val downloadService: TileDownloadService
) : CoroutineWorker(context, params) {

    /** Runs one attempt. Returns retry if tiles are left that are worth another one. */
    override suspend fun doWork(): Result = try {
        isRunning = true
        if (downloadService.completeRegions()) Result.success() else Result.retry()
    } catch (e: CancellationException) {
        throw e // WorkManager stopped the work (network lost, time used up)
    } catch (e: Exception) {
        Log.e(TAG, "Completing the regions failed", e)
        Result.retry()
    } finally {
        isRunning = false
    }

    companion object {
        private const val TAG = "RegionCompletionWorker"

        /** Unique work name, so there is only one completion at a time. */
        private const val WORK_NAME = "openhiker_region_completion"

        /**
         * Minutes until the second attempt; WorkManager doubles them for each further one. Also
         * how long opening the app leaves a server alone that failed (see [isServerResting]).
         */
        const val RETRY_MINUTES = 15L

        /** Whether an attempt is being made now. */
        @Volatile
        private var isRunning = false

        /**
         * When a map server last failed tile after tile, or null if none did since the app's
         * process started. On the clock that also runs while the device sleeps.
         */
        @Volatile
        private var serverFailedAtMs: Long? = null

        /** Remembers that a map server just failed tile after tile (see [isServerResting]). */
        fun serverFailed() {
            serverFailedAtMs = SystemClock.elapsedRealtime()
        }

        /**
         * Tries at once to complete the regions, unless an attempt is running already or a map
         * server failed a short while ago. The attempt that is scheduled then stays as it is.
         */
        fun runNow(context: Context) {
            if (isRunning) return
            if (isServerResting(serverFailedAtMs, SystemClock.elapsedRealtime())) {
                Log.i(TAG, "A map server failed a short while ago, so the scheduled attempt stays as it is")
                return
            }
            schedule(context, delayMinutes = 0)
        }

        /**
         * Schedules an attempt to complete the regions. Does nothing much if none is incomplete.
         *
         * Replaces an attempt that is scheduled for later or running.
         *
         * @param context Any context.
         * @param delayMinutes Minutes to wait before the first attempt.
         */
        fun schedule(context: Context, delayMinutes: Long) {
            val request = OneTimeWorkRequestBuilder<RegionCompletionWorker>()
                .setConstraints(
                    Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()
                )
                .setInitialDelay(delayMinutes, TimeUnit.MINUTES)
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, RETRY_MINUTES, TimeUnit.MINUTES)
                .build()
            WorkManager.getInstance(context)
                .enqueueUniqueWork(WORK_NAME, ExistingWorkPolicy.REPLACE, request)
        }
    }
}
