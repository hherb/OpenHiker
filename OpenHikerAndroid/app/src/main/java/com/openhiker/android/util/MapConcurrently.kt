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

package com.openhiker.android.util

import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore

/**
 * Runs [transform] on every item, several at a time, and emits each result as it finishes.
 *
 * Two limits keep the work polite to whatever [transform] talks to (for example a tile
 * server): at most [maxInFlight] transforms run at once, and a new one starts no sooner
 * than [startIntervalMs] after the previous one started.
 *
 * Results arrive in completion order, not input order, so each is paired with its item.
 * The collector runs one result at a time; a slow collector slows the transforms down
 * once 64 results (the default channel buffer) are waiting, so results never pile up
 * without limit. An exception thrown by [transform] cancels the remaining work and
 * fails the flow; a collector that stops cancels it too.
 *
 * @param items The inputs to process.
 * @param maxInFlight Maximum number of transforms running at the same time.
 * @param startIntervalMs Minimum time in milliseconds between two transform starts.
 * @param transform The suspending work to run for each item.
 * @return A cold flow of (item, result) pairs.
 */
fun <T, R> mapConcurrently(
    items: Iterable<T>,
    maxInFlight: Int,
    startIntervalMs: Long,
    transform: suspend (T) -> R
): Flow<Pair<T, R>> = channelFlow {
    val inFlight = Semaphore(maxInFlight)
    for (item in items) {
        inFlight.acquire()
        launch {
            try {
                send(item to transform(item))
            } finally {
                inFlight.release()
            }
        }
        delay(startIntervalMs)
    }
}
