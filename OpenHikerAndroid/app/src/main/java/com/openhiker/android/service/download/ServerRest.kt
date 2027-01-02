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

import java.util.concurrent.TimeUnit

/**
 * Remembers how long the map servers are to be left alone, after they asked for a pause or
 * failed. One memory for all servers and all downloads, kept until the app's process ends.
 * Same rules as Apple's `RegionCompleter`; what a download reports differs in one case (see
 * [leavingServerAlone]): Apple does not report the pause of a download that was cancelled or
 * failed (#165). Safe to use from several threads.
 *
 * @param nowMs A clock in milliseconds that never jumps and that also runs while the device
 *   sleeps; its origin does not matter.
 */
internal class ServerRest(private val nowMs: () -> Long) {

    /** When the longest pause a server asked for ends; not in the future if there is none. */
    private var pauseEndMs = nowMs()

    /** When the rest after a server ended the requests is over (see [start]); not in the future if there is none. */
    private var restEndMs = pauseEndMs

    /** Whether a pause still lasts. No incomplete region is then completed. */
    val isPaused: Boolean
        @Synchronized get() = nowMs() < pauseEndMs

    /**
     * Whether opening the app must not ask a server for tiles: a pause still lasts, or a server
     * ended the requests less than [RegionCompletionWorker.RETRY_MINUTES] minutes ago (see
     * [start]). In the latter case an attempt that runs or is due still tries every region: the
     * server may fail for the tiles of one region only. A download the user starts is never
     * held back.
     */
    val isResting: Boolean
        @Synchronized get() = nowMs() < maxOf(pauseEndMs, restEndMs)

    /** Remembers a pause of [waitMs] milliseconds from now. One that lasts longer is kept (#161). */
    @Synchronized
    fun pause(waitMs: Long) {
        val now = nowMs()
        pauseEndMs = maxOf(pauseEndMs, now + waitMs.coerceAtMost(Long.MAX_VALUE - now))
    }

    /**
     * Remembers that a server just ended the requests: it failed tile after tile (#153), or it
     * asked for a pause, however short (#161).
     */
    @Synchronized
    fun start() {
        restEndMs = nowMs() + TimeUnit.MINUTES.toMillis(RegionCompletionWorker.RETRY_MINUTES)
    }
}
