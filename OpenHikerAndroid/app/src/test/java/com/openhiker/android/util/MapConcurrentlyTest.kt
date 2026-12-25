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
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Tests [mapConcurrently] on virtual time: its limits, its results and how it stops. */
class MapConcurrentlyTest {

    @Test
    fun `every item is transformed exactly once`() = runTest {
        val results = mapConcurrently((1..20).toList(), maxInFlight = 4, startIntervalMs = 10) {
            delay(100)
            it * 2
        }.toList()

        assertEquals((1..20).map { it to it * 2 }, results.sortedBy { it.first })
    }

    @Test
    fun `no more than maxInFlight transforms run at once, and the limit is reached`() = runTest {
        var running = 0
        var peak = 0

        mapConcurrently((1..20).toList(), maxInFlight = 3, startIntervalMs = 10) {
            running++
            peak = maxOf(peak, running)
            delay(1_000)
            running--
        }.toList()

        assertEquals(3, peak)
    }

    @Test
    fun `transforms start at least startIntervalMs apart`() = runTest {
        val startTimes = mutableListOf<Long>()

        // Transforms finish instantly, so only the interval holds the starts apart.
        mapConcurrently((1..10).toList(), maxInFlight = 5, startIntervalMs = 50) {
            startTimes += testScheduler.currentTime
        }.toList()

        assertEquals(10, startTimes.size)
        assertTrue(startTimes.zipWithNext().all { (a, b) -> b - a >= 50 })
    }

    @Test
    fun `a collector that stops cancels the transforms still running`() = runTest {
        var started = 0
        var finished = 0

        mapConcurrently((1..20).toList(), maxInFlight = 3, startIntervalMs = 10) {
            started++
            delay(100L * it)
            finished++
        }.first()
        testScheduler.advanceUntilIdle()

        assertEquals(1, finished)
        assertTrue(started < 20)
    }

    @Test
    fun `a failing transform fails the flow`() = runTest {
        val failure = runCatching {
            mapConcurrently(listOf(1, 2, 3), maxInFlight = 2, startIntervalMs = 10) {
                if (it == 2) throw IllegalStateException("boom")
                it
            }.toList()
        }.exceptionOrNull()

        assertTrue(failure is IllegalStateException)
    }
}
