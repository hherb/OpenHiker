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

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Tests [ServerRest]: how long the map servers are left alone (#153, #161). */
class ServerRestTest {

    private var nowMs = 5_000L
    private val rest = ServerRest { nowMs }
    private val restMs = RegionCompletionWorker.RETRY_MINUTES * 60_000
    private val hourMs = 60 * 60_000L

    @Test
    fun `a server that gave no reason may be asked at once`() {
        rest.pause(0)
        assertFalse(rest.isPaused)
        assertFalse(rest.isResting)
    }

    @Test
    fun `opening the app leaves a server alone until the retry time is over`() {
        rest.start()
        assertTrue(rest.isResting)
        nowMs += restMs - 1
        assertTrue(rest.isResting)
        nowMs += 1
        assertFalse(rest.isResting)
    }

    @Test
    fun `a rest does not keep the other regions from being tried`() {
        rest.start()
        assertFalse(rest.isPaused)
    }

    @Test
    fun `a pause lasts although another download ends without one or with a shorter one`() {
        rest.pause(hourMs)
        nowMs += restMs
        rest.pause(0)
        rest.pause(60_000)
        nowMs += hourMs - restMs - 1
        assertTrue(rest.isPaused)
        nowMs += 1
        assertFalse(rest.isPaused)
    }

    @Test
    fun `opening the app waits out a pause that is longer than the retry time`() {
        rest.pause(hourMs)
        rest.start()
        nowMs += hourMs - 1
        assertTrue(rest.isResting)
        nowMs += 1
        assertFalse(rest.isResting)
    }

    @Test
    fun `a pause without end does not overflow`() {
        rest.pause(Long.MAX_VALUE)
        assertEquals(listOf(true, true), listOf(rest.isPaused, rest.isResting))
    }
}
