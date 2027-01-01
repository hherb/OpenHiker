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

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Tests [TileServerGate], which spaces a download's requests and holds them back in a pause. */
@OptIn(ExperimentalCoroutinesApi::class)
class TileServerGateTest {

    /** When each request was let through, on the virtual clock. */
    private val startsMs = mutableListOf<Long>()

    /** A gate on the test's virtual clock, with 50 ms between two requests. */
    private fun TestScope.gate(onPause: () -> Unit = {}) =
        TileServerGate(startIntervalMs = 50, nowMs = { currentTime }, onPause = onPause)

    /** Starts [count] requests at once and records when each is let through. */
    private fun TestScope.launchRequests(gate: TileServerGate, count: Int) = repeat(count) {
        launch {
            gate.awaitTurn()
            startsMs += currentTime
        }
    }

    @Test
    fun `requests are spaced`() = runTest {
        launchRequests(gate(), count = 3)
        advanceUntilIdle()
        assertEquals(listOf(0L, 50L, 100L), startsMs)
    }

    @Test
    fun `waiting requests are held back by a pause and spaced after it`() = runTest {
        val gate = gate()
        launchRequests(gate, count = 4)
        launch {
            delay(60)
            gate.pause(1_000)
        }
        advanceUntilIdle()
        assertEquals(listOf(0L, 50L, 1_060L, 1_110L), startsMs)
    }

    @Test
    fun `a longer pause extends the running one, a shorter one does not cut it`() = runTest {
        var reported = 0
        val gate = gate(onPause = { reported++ })
        gate.pause(1_000)
        gate.pause(3_000)
        gate.pause(500)
        launchRequests(gate, count = 1)
        advanceUntilIdle()
        assertEquals(listOf(3_000L), startsMs)
        assertEquals(2, reported)
    }

    @Test
    fun `the gate is paused until the pause is over`() = runTest {
        val gate = gate()
        assertFalse(gate.isPaused)
        assertEquals(0, gate.pauseLeftMs)
        gate.pause(1_000)
        assertTrue(gate.isPaused)
        delay(400)
        assertEquals(600, gate.pauseLeftMs)
        delay(600)
        assertFalse(gate.isPaused)
        delay(1)
        assertEquals(0, gate.pauseLeftMs)
    }
}
