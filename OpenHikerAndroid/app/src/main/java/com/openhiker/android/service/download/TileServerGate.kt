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

import kotlinx.coroutines.delay

/** Nanoseconds in a millisecond, to read the monotonic clock in milliseconds. */
private const val NANOS_PER_MS = 1_000_000L

/**
 * Lets the tile requests of one region download through, one after the other.
 *
 * All requests of the download, retries included, wait here for their turn. So they stay
 * [startIntervalMs] apart, and when the server asks one tile for a pause, no other tile
 * bothers it either until the pause is over (#137). Requests already on their way are not
 * stopped. Safe to use from several threads.
 *
 * @param startIntervalMs Minimum time in milliseconds between two requests.
 * @param nowMs A clock in milliseconds that never jumps; its origin does not matter.
 * @param onPause Called when a pause begins or gets longer, on the thread that asked for it.
 */
internal class TileServerGate(
    private val startIntervalMs: Long,
    private val nowMs: () -> Long = { System.nanoTime() / NANOS_PER_MS },
    private val onPause: () -> Unit = {}
) {
    /** When the next request that asks for a turn may start, if there is no pause. */
    private var nextTurnMs = nowMs()

    /** When the server's pause ends; in the past if there is none. */
    private var pausedUntilMs = nextTurnMs

    /** How many tiles the server has delivered so far. */
    @get:Synchronized
    var tilesDelivered = 0
        private set

    /** Whether the server's pause is still running. */
    val isPaused: Boolean
        @Synchronized get() = nowMs() < pausedUntilMs

    /** How many milliseconds the server's pause still lasts; 0 if there is none. */
    val pauseLeftMs: Long
        @Synchronized get() = (pausedUntilMs - nowMs()).coerceAtLeast(0)

    /** Suspends until a request may be sent. */
    suspend fun awaitTurn() {
        // A pause may begin while this request waits, so look again afterwards
        do delay(reserveTurn()) while (isPaused)
    }

    /**
     * Holds back all requests for the next [waitMs] milliseconds. A pause that already
     * lasts longer is kept.
     */
    fun pause(waitMs: Long) {
        val isLonger = synchronized(this) {
            val now = nowMs()
            val until = now + waitMs.coerceAtMost(Long.MAX_VALUE - now)
            (until > pausedUntilMs).also { if (it) pausedUntilMs = until }
        }
        if (isLonger) onPause()
    }

    /** Counts a tile that the server delivered. */
    @Synchronized
    fun tileArrived() {
        tilesDelivered++
    }

    /** Takes the next free turn and returns how many milliseconds away it is. */
    @Synchronized
    private fun reserveTurn(): Long {
        val now = nowMs()
        val turn = maxOf(now, nextTurnMs, pausedUntilMs)
        nextTurnMs = turn + startIntervalMs
        return turn - now
    }
}
